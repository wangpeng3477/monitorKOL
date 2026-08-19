package org.example.binance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 已推送订单 ID 的持久化存储，负责去重。
 * <p>
 * 进程重启后不会重复推送旧记录。为避免文件无限增长，只保留最近 MAX_KEEP 条。
 */
@Component
public class SeenStore {

    private static final int MAX_KEEP = 2000;

    private final MonitorProperties props;
    /** LinkedHashSet 保留插入顺序，裁剪时可以丢掉最早的 */
    private final LinkedHashSet<String> seen = new LinkedHashSet<String>();
    /**
     * 已建立基线的带单员。
     * <p>
     * 基线是按人记录的，不是全局的：中途新增一个带单员时，他的历史记录应当静默入库，
     * 而不是被当成新增刷一屏通知。
     */
    private final LinkedHashSet<String> baselined = new LinkedHashSet<String>();
    private Path file;
    private boolean firstRun;

    public SeenStore(MonitorProperties props) {
        this.props = props;
    }

    /**
     * 容器启动时加载历史状态。文件不存在视为首次运行。
     */
    @PostConstruct
    public void load() {
        this.file = Paths.get(props.getStateFile());
        if (!Files.exists(file)) {
            firstRun = true;
            System.out.println("[INFO] 未找到状态文件 " + file.toAbsolutePath()
                    + "，本次为首次运行，仅记录基线不推送通知");
            return;
        }
        try {
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            JSONObject root = JSON.parseObject(text);
            if (root != null && root.getJSONArray("seenIds") != null) {
                List<String> ids = root.getJSONArray("seenIds").toJavaList(String.class);
                seen.addAll(ids);
            }
            if (root != null && root.getJSONArray("baselinedPortfolios") != null) {
                baselined.addAll(root.getJSONArray("baselinedPortfolios").toJavaList(String.class));
            }
            System.out.println("[INFO] 已加载状态文件，历史记录 " + seen.size()
                    + " 条，已建基线的带单员 " + baselined);
        } catch (Exception e) {
            // 状态文件损坏不应导致监控停摆，退化为首次运行
            firstRun = true;
            System.out.println("[WARN] 状态文件解析失败，按首次运行处理：" + e.getMessage());
        }
    }

    public boolean isFirstRun() {
        return firstRun;
    }

    /** 该带单员是否已建立基线。未建立时其记录只入库不推送 */
    public boolean isBaselined(String portfolioId) {
        return baselined.contains(portfolioId);
    }

    public void markBaselined(String portfolioId) {
        baselined.add(portfolioId);
    }

    public boolean contains(String id) {
        return seen.contains(id);
    }

    public void add(String id) {
        seen.add(id);
    }

    /**
     * 原子写入：先写临时文件再 move，避免进程被杀时留下半截文件。
     */
    public void save() {
        try {
            trim();
            JSONObject root = new JSONObject();
            root.put("updatedAt", System.currentTimeMillis());
            root.put("seenIds", new ArrayList<String>(seen));
            root.put("baselinedPortfolios", new ArrayList<String>(baselined));

            Path parent = file.toAbsolutePath().getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Path tmp = Paths.get(file.toAbsolutePath().toString() + ".tmp");
            Files.write(tmp, JSON.toJSONBytes(root));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            firstRun = false;
        } catch (IOException e) {
            System.out.println("[ERROR] 状态文件写入失败，下次可能重复推送：" + e.getMessage());
        }
    }

    private void trim() {
        int over = seen.size() - MAX_KEEP;
        if (over <= 0) {
            return;
        }
        // LinkedHashSet 无索引删除，用迭代器从头丢
        Iterator<String> it = seen.iterator();
        for (int i = 0; i < over && it.hasNext(); i++) {
            it.next();
            it.remove();
        }
    }

    public int size() {
        return seen.size();
    }
}
