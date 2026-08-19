package org.example.htx;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.apache.http.HttpHost;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.example.binance.MonitorProperties;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HTX USDT 本位永续合约客户端，只覆盖跟单需要的几件事：
 * 查合约规格、查权益、查持仓、查杠杆、下单。
 * <p>
 * <b>用的是 v5 接口。</b>该账户的全仓与逐仓账户已合并为统一账户，
 * v1 那套按全仓/逐仓拆分的账户/持仓/下单接口一律返回 err 6023，
 * 替代品是 /v5/* 这一套（2026-08 实测确认）：
 * <pre>
 * GET  /v5/account/balance        账户权益
 * GET  /v5/trade/position/opens   当前持仓
 * GET  /v5/position/lever         各合约当前杠杆
 * POST /v5/trade/order            下单
 * POST /v5/trade/position         市价全平
 * </pre>
 * 下单与撤单已用真实限价单实测联通（挂远离市价的单再撤掉）。本类没实现撤单，
 * 因为跟单全程只用市价单、不会留挂单；真要用，路径是 POST /v5/trade/cancel_order，
 * 参数 {@code contract_code + margin_mode + order_id}，少 margin_mode 会报 code 1067。
 * <p>
 * 其他查询接口的参数坑：{@code /v5/trade/order/history} 必须同时给
 * contract_code 与 margin_mode；{@code /v5/trade/order/details} 用
 * contract_code + start_time + end_time。
 * <p>
 * v5 与 v1 的差异不只是路径：
 * <ul>
 *   <li>响应信封是 {@code {"code":200,"data":...,"message":"Success"}}，不是 status/data</li>
 *   <li>下单方向字段叫 {@code side} 而非 {@code direction}</li>
 *   <li>委托类型字段叫 {@code type}，且只有 market / limit / post_only；
 *       v1 的 opponent、optimal_N 移到了独立的 {@code price_match} 字段，
 *       fok / ioc 移到了 {@code time_in_force}</li>
 *   <li><b>没有 {@code offset} 字段</b>。开平由 side 与 position_side 的组合决定：
 *       buy+long 开多、sell+short 开空、sell+long 平多、buy+short 平空。
 *       正因为开平不再显式声明，平仓单必须带 {@code reduce_only=1}，
 *       否则一旦张数算多就会反手开出反向仓位</li>
 *   <li>杠杆不在下单参数里，是合约维度的独立设置</li>
 * </ul>
 * 合约规格仍用 v1 的公共接口，那个没有被下线。
 */
@Component
public class HtxClient {

    /** HTX 侧的业务或通信失败，统一包一层，交由上层降级成"跟单失败"而非中断调度 */
    public static class HtxException extends Exception {
        /** HTX 业务错误码，非业务错误时为 0 */
        private final int errCode;

        public HtxException(String message) {
            this(message, 0);
        }

        public HtxException(String message, int errCode) {
            super(message);
            this.errCode = errCode;
        }

        public HtxException(String message, Throwable cause) {
            super(message, cause);
            this.errCode = 0;
        }

        public int getErrCode() {
            return errCode;
        }
    }

    /**
     * 「新功能暂不可用」。v1 的账户/持仓/委托/下单接口在统一账户下都返回这个码，
     * 留着做识别用：一旦出现说明又调到了老接口。
     */
    private static final int ERR_FEATURE_UNAVAILABLE = 6023;

    /** 合约规格。USDT 永续下单以「张」为单位，一张等于 contractSize 个币 */
    public static class ContractInfo {
        private final String contractCode;
        private final BigDecimal contractSize;

        ContractInfo(String contractCode, BigDecimal contractSize) {
            this.contractCode = contractCode;
            this.contractSize = contractSize;
        }

        public String getContractCode() {
            return contractCode;
        }

        public BigDecimal getContractSize() {
            return contractSize;
        }
    }

    /** 账户资金 */
    public static class AccountBalance {
        private final BigDecimal equity;
        private final BigDecimal availableMargin;

        AccountBalance(BigDecimal equity, BigDecimal availableMargin) {
            this.equity = equity;
            this.availableMargin = availableMargin;
        }

        /** 账户权益，已含未实现盈亏 */
        public BigDecimal getMarginBalance() {
            return equity;
        }

        /** 可用保证金，未知时为 null */
        public BigDecimal getMarginAvailable() {
            return availableMargin;
        }
    }

    /** 合约规格公共接口，未被下线，仍用 v1 */
    private static final String PATH_CONTRACT_INFO = "/linear-swap-api/v1/swap_contract_info";
    private static final String PATH_V5_BALANCE = "/v5/account/balance";
    private static final String PATH_V5_POSITIONS = "/v5/trade/position/opens";
    private static final String PATH_V5_LEVER = "/v5/position/lever";
    private static final String PATH_V5_ORDER = "/v5/trade/order";
    private static final String PATH_V5_CLOSE_POSITION = "/v5/trade/position";

    /** 合约规格几乎不变，缓存 6 小时足够，避免每单都拉一次全量列表 */
    private static final long CONTRACT_CACHE_TTL_MS = 6 * 3600_000L;

    private final HtxProperties props;
    private final CloseableHttpClient httpClient;
    /** client_order_id 需要在 8 小时内唯一，用毫秒 + 自增序号拼 */
    private final AtomicLong clientOrderSeq = new AtomicLong(0);

    private volatile Map<String, ContractInfo> contractCache;
    private volatile long contractCacheAt;

    public HtxClient(HtxProperties props, MonitorProperties monitorProps) {
        this.props = props;

        RequestConfig.Builder rc = RequestConfig.custom()
                .setConnectTimeout(8_000)
                .setSocketTimeout(12_000)
                .setConnectionRequestTimeout(8_000);

        HttpClientBuilder builder = HttpClients.custom();
        if (props.isViaProxy() && monitorProps.hasProxy()) {
            HttpHost proxy = new HttpHost(monitorProps.getProxyHost(), monitorProps.getProxyPort());
            rc.setProxy(proxy);
            builder.setProxy(proxy);
            System.out.println("[INFO] HTX 请求走代理 "
                    + monitorProps.getProxyHost() + ":" + monitorProps.getProxyPort());
        }
        this.httpClient = builder.setDefaultRequestConfig(rc.build()).build();
    }

    // ---------- 合约规格 ----------

    /**
     * 查合约规格。HTX 上没有该合约时返回 null，由上层跳过该信号。
     */
    public ContractInfo contractInfo(String contractCode) throws HtxException {
        Map<String, ContractInfo> cache = contractCache;
        if (cache == null || System.currentTimeMillis() - contractCacheAt > CONTRACT_CACHE_TTL_MS) {
            cache = loadContracts();
            contractCache = cache;
            contractCacheAt = System.currentTimeMillis();
        }
        return cache.get(contractCode.toUpperCase(Locale.ROOT));
    }

    private Map<String, ContractInfo> loadContracts() throws HtxException {
        String body = execute(new HttpGet(props.getBaseUrl() + PATH_CONTRACT_INFO), PATH_CONTRACT_INFO);
        JSONArray list = dataArray(body, PATH_CONTRACT_INFO);

        Map<String, ContractInfo> map = new HashMap<String, ContractInfo>();
        for (int i = 0; i < list.size(); i++) {
            JSONObject item = list.getJSONObject(i);
            if (item == null) {
                continue;
            }
            String code = item.getString("contract_code");
            BigDecimal size = item.getBigDecimal("contract_size");
            Integer contractStatus = item.getInteger("contract_status");
            if (code == null || size == null || size.signum() <= 0) {
                continue;
            }
            // contract_status 1 才是正常可交易，其余是暂停/交割中，下单必然被拒
            if (contractStatus != null && contractStatus != 1) {
                continue;
            }
            map.put(code.toUpperCase(Locale.ROOT), new ContractInfo(code, size));
        }
        System.out.println("[INFO] 已加载 HTX 合约规格 " + map.size() + " 个");
        return map;
    }

    // ---------- 账户 ----------

    /**
     * 查 USDT 账户权益与可用保证金。
     * <p>
     * v5 把明细放在 data.details 里按币种拆分，这里只取 USDT 那条。
     * equity 已经含未实现盈亏，available_margin 是还能用来开新仓的部分。
     */
    public AccountBalance accountBalance() throws HtxException {
        JSONObject data = dataObject(signedGet(PATH_V5_BALANCE, null), PATH_V5_BALANCE);
        JSONArray details = data.getJSONArray("details");
        if (details == null) {
            throw new HtxException("账户余额响应缺少 details");
        }
        for (int i = 0; i < details.size(); i++) {
            JSONObject d = details.getJSONObject(i);
            if (d == null || !"USDT".equalsIgnoreCase(d.getString("currency"))) {
                continue;
            }
            BigDecimal equity = d.getBigDecimal("equity");
            if (equity == null) {
                throw new HtxException("USDT 账户明细缺少 equity");
            }
            return new AccountBalance(equity, d.getBigDecimal("available_margin"));
        }
        throw new HtxException("账户余额里没有 USDT 明细，请确认已开通 USDⓈ 本位合约");
    }

    // ---------- 持仓 ----------

    /**
     * 查某个方向的可平数量（张）。
     *
     * @param positionSide 持仓方向，long 或 short
     * @return 可平张数，无持仓返回 0
     */
    public BigDecimal availableToClose(String contractCode, String positionSide) throws HtxException {
        JSONArray list = dataArray(signedGet(PATH_V5_POSITIONS, null), PATH_V5_POSITIONS);

        BigDecimal total = BigDecimal.ZERO;
        for (int i = 0; i < list.size(); i++) {
            JSONObject p = list.getJSONObject(i);
            if (p == null) {
                continue;
            }
            if (!contractCode.equalsIgnoreCase(p.getString("contract_code"))) {
                continue;
            }
            if (!positionSide.equalsIgnoreCase(p.getString("position_side"))) {
                continue;
            }
            // available 是扣掉挂单冻结后真正可平的部分，比 volume 更贴合实际
            BigDecimal available = p.getBigDecimal("available");
            if (available == null) {
                available = p.getBigDecimal("volume");
            }
            if (available != null && available.signum() > 0) {
                total = total.add(available);
            }
        }
        return total;
    }

    /**
     * 查该合约该方向当前生效的杠杆倍数。
     * <p>
     * v5 的下单参数里没有 lever_rate，杠杆是合约维度的独立设置。
     * 仓位换算必须用交易所的实际值，否则算出来的保证金和真实占用不符。
     *
     * @return 查不到时返回 null
     */
    public Integer leverageOf(String contractCode, String positionSide) throws HtxException {
        JSONArray list = dataArray(signedGet(PATH_V5_LEVER, null), PATH_V5_LEVER);
        Integer fallback = null;
        for (int i = 0; i < list.size(); i++) {
            JSONObject l = list.getJSONObject(i);
            if (l == null || !contractCode.equalsIgnoreCase(l.getString("contract_code"))) {
                continue;
            }
            Integer lever = l.getInteger("lever_rate");
            if (lever == null) {
                continue;
            }
            if (positionSide.equalsIgnoreCase(l.getString("position_side"))) {
                return lever;
            }
            // 该合约存在但方向不匹配，先留着兜底
            fallback = lever;
        }
        return fallback;
    }

    // ---------- 下单 ----------

    /**
     * 下单。
     *
     * @param side         buy 或 sell
     * @param positionSide long 或 short
     * @param volume       张数，必须为正整数
     * @param reduceOnly   true 表示只减仓，平仓单必须传 true
     * @return 交易所返回的订单号
     */
    public String placeOrder(String contractCode, String side, String positionSide,
                             long volume, boolean reduceOnly) throws HtxException {
        Map<String, Object> body = orderBody(contractCode, side, positionSide, volume, reduceOnly);
        // 只有下单才需要，便于在 HTX 后台对账时区分是本程序下的单
        body.put("client_order_id", String.valueOf(nextClientOrderId()));

        JSONObject data = dataObject(signedPost(PATH_V5_ORDER, body), PATH_V5_ORDER);
        String orderId = data.getString("order_id");
        if (orderId == null) {
            orderId = data.getString("order_id_str");
        }
        if (orderId == null) {
            throw new HtxException("下单响应缺少 order_id：" + brief(data.toJSONString()));
        }
        return orderId;
    }

    /**
     * 构造 v5 下单请求体。演练模式也用它生成给人看的报文，保证与真实请求一致。
     * <p>
     * 严格按官方参数表来，别照搬 v1：没有 offset、没有 lever_rate，
     * 方向是 side + position_side 的组合，数量与价格都是字符串类型。
     */
    public Map<String, Object> orderBody(String contractCode, String side, String positionSide,
                                         long volume, boolean reduceOnly) {
        Map<String, Object> req = new HashMap<String, Object>();
        req.put("contract_code", contractCode);
        req.put("margin_mode", props.getMarginMode() == HtxProperties.MarginMode.CROSS
                ? "cross" : "isolated");
        req.put("position_side", positionSide);
        req.put("side", side);
        req.put("type", props.getOrderPriceType());
        // 文档里 volume 是 String
        req.put("volume", String.valueOf(volume));
        req.put("time_in_force", "gtc");
        if (reduceOnly) {
            // 平仓的唯一保险：v5 没有 offset，不带这个的话张数算多就会反手开仓
            req.put("reduce_only", 1);
        }
        if (props.hasPriceMatch()) {
            // 对手价 / 最优 N 档，与 price 互斥
            req.put("price_match", props.getPriceMatch());
        }
        return req;
    }

    /**
     * 市价全平指定持仓。
     * <p>
     * 相比「查可平量再按张数下单」，这个接口不需要传 volume，
     * 消除了查询与下单之间持仓发生变化导致张数过期的竞态。全平场景应优先用它。
     *
     * @param positionSide long 或 short
     * @return 交易所返回的订单号
     */
    public String closePosition(String contractCode, String positionSide) throws HtxException {
        Map<String, Object> body = closePositionBody(contractCode, positionSide);
        body.put("client_order_id", String.valueOf(nextClientOrderId()));

        JSONObject data = dataObject(signedPost(PATH_V5_CLOSE_POSITION, body), PATH_V5_CLOSE_POSITION);
        String orderId = data.getString("order_id");
        if (orderId == null) {
            orderId = data.getString("order_id_str");
        }
        if (orderId == null) {
            throw new HtxException("全平响应缺少 order_id：" + brief(data.toJSONString()));
        }
        return orderId;
    }

    /**
     * 全平请求体。只有三个必填项，没有 volume 也没有委托类型 —— 该接口恒为市价。
     */
    public Map<String, Object> closePositionBody(String contractCode, String positionSide) {
        Map<String, Object> req = new HashMap<String, Object>();
        req.put("contract_code", contractCode);
        req.put("margin_mode", props.getMarginMode() == HtxProperties.MarginMode.CROSS
                ? "cross" : "isolated");
        req.put("position_side", positionSide);
        return req;
    }

    /**
     * client_order_id 取值范围 [1, 9223372036854775807]。
     * 毫秒时间戳 × 1000 加自增位，既保证单调递增也不会在同一毫秒内重复。
     */
    private long nextClientOrderId() {
        return System.currentTimeMillis() * 1000L + (clientOrderSeq.incrementAndGet() % 1000L);
    }

    // ---------- HTTP ----------

    private String signedGet(String path, Map<String, String> bizParams) throws HtxException {
        requireCredentials();
        String url = HtxSigner.signedUrl(props.getBaseUrl(), "GET", path,
                props.getAccessKey(), props.getSecretKey(), bizParams);
        return execute(new HttpGet(url), path);
    }

    private String signedPost(String path, Map<String, Object> body) throws HtxException {
        requireCredentials();
        String url = HtxSigner.signedUrl(props.getBaseUrl(), "POST", path,
                props.getAccessKey(), props.getSecretKey());

        HttpPost post = new HttpPost(url);
        StringEntity entity = new StringEntity(JSON.toJSONString(body), StandardCharsets.UTF_8);
        entity.setContentType("application/json");
        post.setEntity(entity);
        return execute(post, path);
    }

    private void requireCredentials() throws HtxException {
        if (!props.hasCredentials()) {
            throw new HtxException("未配置 htx.access-key / htx.secret-key，无法调用私有接口");
        }
    }

    private String execute(HttpRequestBase request, String path) throws HtxException {
        request.setHeader("accept", "application/json");
        request.setHeader("content-type", "application/json");
        try {
            CloseableHttpResponse response = httpClient.execute(request);
            try {
                int status = response.getStatusLine().getStatusCode();
                String text = response.getEntity() == null ? ""
                        : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                if (status < 200 || status >= 300) {
                    throw new HtxException("HTTP " + status
                            + (path == null ? "" : " " + path) + "：" + brief(text));
                }
                return text;
            } finally {
                response.close();
            }
        } catch (IOException e) {
            throw new HtxException("请求 HTX 失败（" + e.getClass().getSimpleName() + "）："
                    + e.getMessage()
                    + (props.isViaProxy() ? "" : "。若本地网络访问不了 api.hbdm.com，可把 htx.via-proxy 设为 true"), e);
        } finally {
            request.releaseConnection();
        }
    }

    /**
     * 拆信封。v5 用 {@code code/data/message}，v1 公共接口用 {@code status/data}，两种都认。
     */
    private JSONObject envelope(String responseBody, String path) throws HtxException {
        JSONObject root;
        try {
            root = JSON.parseObject(responseBody);
        } catch (Exception e) {
            throw new HtxException("响应不是合法 JSON：" + brief(responseBody));
        }
        if (root == null) {
            throw new HtxException("响应为空：" + path);
        }

        Integer code = root.getInteger("code");
        if (code != null) {
            if (code == 200) {
                return root;
            }
            throw new HtxException("HTX 返回错误 code=" + code
                    + " message=" + root.getString("message") + "（" + path + "）", code);
        }

        String status = root.getString("status");
        if (status != null && !"ok".equalsIgnoreCase(status)) {
            Integer errCode = root.getInteger("err_code");
            int ec = errCode == null ? 0 : errCode;
            String msg = "HTX 返回错误 err_code=" + ec + " err_msg=" + root.getString("err_msg");
            if (ec == ERR_FEATURE_UNAVAILABLE) {
                msg += "\n  这是 v1 老接口在统一账户下的表现，说明代码又调到了已下线的路径，"
                        + "账户/持仓/下单应改用 /v5/*。";
            }
            throw new HtxException(msg, ec);
        }
        return root;
    }

    private JSONArray dataArray(String responseBody, String path) throws HtxException {
        Object data = envelope(responseBody, path).get("data");
        if (!(data instanceof JSONArray)) {
            throw new HtxException("响应 data 不是数组：" + brief(responseBody));
        }
        return (JSONArray) data;
    }

    private JSONObject dataObject(String responseBody, String path) throws HtxException {
        Object data = envelope(responseBody, path).get("data");
        if (!(data instanceof JSONObject)) {
            throw new HtxException("响应 data 不是对象：" + brief(responseBody));
        }
        return (JSONObject) data;
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    /** 便于日志展示的金额格式 */
    static String money(BigDecimal v) {
        return v == null ? "-" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    @PreDestroy
    public void close() {
        try {
            httpClient.close();
        } catch (IOException ignore) {
            // 关闭失败无需处理
        }
    }
}
