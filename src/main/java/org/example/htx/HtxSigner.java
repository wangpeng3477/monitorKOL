package org.example.htx;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

/**
 * HTX 合约接口签名。
 * <p>
 * 待签字符串为四行：
 * <pre>
 * METHOD\n
 * HOST\n
 * PATH\n
 * 按 key 升序排列且已 URL 编码的查询串
 * </pre>
 * 签名结果 base64 后再做一次 URL 编码追加到 Signature 参数。
 * <p>
 * 关键点：POST 的 JSON 请求体<b>不参与</b>签名；查询串必须与最终 URL 上的完全一致，
 * 所以编码只能做一次，签名和拼 URL 复用同一个字符串。
 */
final class HtxSigner {

    /** HTX 要求 UTC 时间，且精确到秒、不带毫秒与时区后缀 */
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private HtxSigner() {
    }

    /**
     * 生成带签名的完整 URL。
     *
     * @param baseUrl 形如 https://api.hbdm.com
     * @param method  大写的 HTTP 方法
     * @param path    接口路径，需以 / 开头
     */
    static String signedUrl(String baseUrl, String method, String path,
                            String accessKey, String secretKey) throws HtxClient.HtxException {
        return signedUrl(baseUrl, method, path, accessKey, secretKey, null);
    }

    /**
     * 生成带签名的完整 URL，支持附加业务查询参数。
     *
     * @param bizParams GET 接口的业务参数，必须一起参与签名，否则验签失败；POST 传 null
     */
    static String signedUrl(String baseUrl, String method, String path,
                            String accessKey, String secretKey,
                            Map<String, String> bizParams) throws HtxClient.HtxException {
        String host = hostOf(baseUrl);

        Map<String, String> params = new TreeMap<String, String>();
        params.put("AccessKeyId", accessKey);
        params.put("SignatureMethod", "HmacSHA256");
        params.put("SignatureVersion", "2");
        params.put("Timestamp", TS_FMT.format(Instant.now()));
        if (bizParams != null) {
            for (Map.Entry<String, String> e : bizParams.entrySet()) {
                if (e.getValue() != null) {
                    params.put(e.getKey(), e.getValue());
                }
            }
        }

        String query = canonicalQuery(params);
        String payload = method + "\n" + host + "\n" + path + "\n" + query;
        String signature = urlEncode(hmacSha256Base64(payload, secretKey));

        return baseUrl + path + "?" + query + "&Signature=" + signature;
    }

    /**
     * 从 baseUrl 里取出主机名。签名用的是纯主机名，不含协议和端口。
     */
    private static String hostOf(String baseUrl) throws HtxClient.HtxException {
        String s = baseUrl == null ? "" : baseUrl.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        int colon = s.indexOf(':');
        if (colon >= 0) {
            s = s.substring(0, colon);
        }
        if (s.isEmpty()) {
            throw new HtxClient.HtxException("htx.base-url 无法解析出主机名：" + baseUrl);
        }
        return s;
    }

    private static String canonicalQuery(Map<String, String> sorted) throws HtxClient.HtxException {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(urlEncode(e.getKey())).append('=').append(urlEncode(e.getValue()));
        }
        return sb.toString();
    }

    private static String hmacSha256Base64(String payload, String secretKey) throws HtxClient.HtxException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new HtxClient.HtxException("当前 JVM 不支持 HmacSHA256");
        } catch (InvalidKeyException e) {
            throw new HtxClient.HtxException("htx.secret-key 不是合法密钥");
        }
    }

    /**
     * URLEncoder 按 form 规则编码，与 RFC 3986 有三处差异，需要手工修正，
     * 否则时间戳里的冒号、签名里的加号会导致验签失败。
     */
    private static String urlEncode(String value) throws HtxClient.HtxException {
        try {
            return URLEncoder.encode(value, "UTF-8")
                    .replace("+", "%20")
                    .replace("*", "%2A")
                    .replace("%7E", "~");
        } catch (UnsupportedEncodingException e) {
            throw new HtxClient.HtxException("UTF-8 编码不可用");
        }
    }
}
