package com.show.p7;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * v2.2.6-beta18（A 方案 P4）：探针脚本清单与清单文件（probe_version）的唯一出口。
 *
 * 为什么要有这个类：
 *   beta16 及以前，脚本清单是写死在 SrDeployer / FtpSrDeployer 里的两个 String 数组，
 *   每加一个脚本就要同时改两处，且顺序靠人工保证。A 方案要求「文件清单改为遍历
 *   assets/sr_probe」，并新增 probe_version（版本号 + 各文件 md5）用于幂等比对。
 *
 * 约定（与 A 方案 §7.1 一致）：
 *   1. 清单以 assets/sr_probe 目录实际内容为准，代码里不再有硬编码清单；
 *   2. 投送顺序固定为「依赖在前、版本号最后」：srparse.awk / srframe.sh / srstream.sh
 *      / srwatch.sh / srboot.sh / srbootinstall.sh / probe_version；
 *      保证「远端能看到 probe_version = 全套已就位」；
 *   3. 所有脚本按纯 LF 下发（CRLF 会让仪表 sh 报 not found，实测踩过）。
 *
 * 注意：srparse.awk 已替换为 A 方案交付的 v4 解析器（7403 B，
 * md5 32f9732ee05290eb085b16da7e8510ca），清单内不再出现 pending-v4；
 * 若日后 assets 内该文件与该指纹不符，清单会追加 fingerprint_mismatch 告警行。
 */
public final class SrProbeAssets {

    private static final String TAG = "SrProbeAssets";

    /** assets 子目录 */
    public static final String DIR = "sr_probe";

    /** 清单文件（纯文本，随脚本一起下发到仪表 /data/p7assist/probe/） */
    public static final String VERSION_FILE = "probe_version";

    /** 本次交付的探针版本号（与 A 方案 §7.1 一致） */
    public static final String VERSION = "v4-20261122";

    /** A 方案给出的 v4 解析器指纹（beta18 起 assets 内 srparse.awk 已与之一致）；不匹配时清单标注 fingerprint_mismatch */
    public static final long V4_AWK_SIZE = 7403L;
    public static final String V4_AWK_MD5 = "32f9732ee05290eb085b16da7e8510ca";

    /** 依赖顺序（先传的被其它脚本依赖） */
    private static final List<String> DEP_ORDER = Arrays.asList(
            "srparse.awk",
            "srframe.sh",
            "srstream.sh",
            "srwatch.sh",
            "srboot.sh",
            "srbootinstall.sh");

    private SrProbeAssets() {
    }

    /**
     * 遍历 assets/sr_probe 得到要下发的文件清单。
     * 顺序：已知依赖顺序 → 其余文件（按名字）→ probe_version 永远最后。
     */
    public static List<String> files(Context ctx) {
        List<String> all = new ArrayList<String>();
        if (ctx == null) {
            return all;
        }
        AssetManager am = ctx.getAssets();
        try {
            String[] names = am.list(DIR);
            if (names != null) {
                for (String n : names) {
                    if (n == null || n.length() == 0) continue;
                    // assets.list 会把子目录也列出来；探针目录下应当全是文件
                    if (!isFile(am, DIR + "/" + n)) continue;
                    if (!all.contains(n)) all.add(n);
                }
            }
        } catch (IOException e) {
            // 读不到 assets 时退回依赖顺序，保证部署器行为可预期（不静默变成空清单）
            all.addAll(DEP_ORDER);
        }

        List<String> out = new ArrayList<String>(all.size() + 1);
        for (String n : DEP_ORDER) {
            if (all.contains(n)) out.add(n);
        }
        List<String> rest = new ArrayList<String>();
        for (String n : all) {
            if (DEP_ORDER.contains(n) || VERSION_FILE.equals(n)) continue;
            rest.add(n);
        }
        java.util.Collections.sort(rest);
        out.addAll(rest);
        if (all.contains(VERSION_FILE)) {
            out.add(VERSION_FILE);           // 版本号最后：远端见到它 = 全套已就位
        }
        return out;
    }

    /** 需要下发的脚本文件（不含 probe_version） */
    public static List<String> scriptFiles(Context ctx) {
        List<String> all = files(ctx);
        List<String> out = new ArrayList<String>(all.size());
        for (String n : all) {
            if (!VERSION_FILE.equals(n)) out.add(n);
        }
        return out;
    }

    private static boolean isFile(AssetManager am, String path) {
        InputStream in = null;
        try {
            in = am.open(path);
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    /* 关闭失败不影响判定 */
                }
            }
        }
    }

    public static byte[] read(Context ctx, String name) throws IOException {
        InputStream in = ctx.getAssets().open(DIR + "/" + name);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                /* 关闭失败不影响已读内容 */
            }
        }
    }

    /** 读取并强制 LF（去掉所有 \r），返回可直接下发的字节 */
    public static byte[] readLf(Context ctx, String name) throws IOException {
        return toLf(read(ctx, name));
    }

    public static byte[] toLf(byte[] raw) {
        if (raw == null || raw.length == 0) return raw;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length);
        for (byte b : raw) {
            if (b != '\r') bos.write(b);
        }
        return bos.toByteArray();
    }

    public static boolean hasCrlf(byte[] raw) {
        if (raw == null) return false;
        for (int i = 0; i + 1 < raw.length; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n') return true;
        }
        return false;
    }

    /**
     * 生成 probe_version 文本（纯文本）：
     *   version=v4-20261122
     *   srparse.awk=<md5>
     *   ...
     * beta18 起 srparse.awk 已是 A 方案交付的 v4 版，正常不会出现告警行；
     * 若该文件指纹再次与 v4 不一致（资源被改动/未同步），追加一行 note 显式标注，
     * 不把旧解析器伪装成 v4。
     */
    public static String manifest(Context ctx) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("version=").append(VERSION).append('\n');
        sb.append("generated_by=P7Show\n");
        List<String> list = files(ctx);
        boolean awkPending = false;
        String awkMd5 = "";
        long awkSize = 0;
        for (String n : list) {
            if (VERSION_FILE.equals(n)) continue;
            byte[] b;
            try {
                b = readLf(ctx, n);
            } catch (IOException e) {
                sb.append(n).append("=ERR\n");
                continue;
            }
            String md5 = md5Hex(b);
            sb.append(n).append('=').append(md5).append('\n');
            if ("srparse.awk".equals(n)) {
                awkMd5 = md5;
                awkSize = b.length;
                awkPending = !(b.length == V4_AWK_SIZE && V4_AWK_MD5.equalsIgnoreCase(md5));
            }
        }
        if (awkPending) {
            sb.append("note=srparse.awk fingerprint_mismatch local=").append(awkSize).append("B/").append(awkMd5)
                    .append(" expected=").append(V4_AWK_SIZE).append("B/").append(V4_AWK_MD5).append('\n');
        }
        sb.append("note=exec_semantics=reboot_required\n");
        return sb.toString();
    }

    public static byte[] manifestBytes(Context ctx) {
        return manifest(ctx).getBytes(StandardCharsets.UTF_8);
    }

    /** 解析 probe_version 文本 → {version, md5Map} */
    public static String[] parseVersion(String text) {
        if (text == null) return null;
        for (String line : text.split("\n")) {
            String s = line.trim();
            if (s.startsWith("version=")) {
                return new String[]{s.substring("version=".length()).trim()};
            }
        }
        return null;
    }

    public static Set<String> manifestKeys(Context ctx, String text) {
        Set<String> out = new HashSet<String>();
        if (text == null) return out;
        for (String line : text.split("\n")) {
            String s = line.trim();
            int i = s.indexOf('=');
            if (i <= 0) continue;
            String k = s.substring(0, i);
            if ("version".equals(k) || "note".equals(k) || "generated_by".equals(k)) continue;
            out.add(k);
        }
        return out;
    }

    /** 从 probe_version 文本里取某文件的 md5 */
    public static String manifestMd5(String text, String name) {
        if (text == null || name == null) return null;
        String prefix = name + "=";
        for (String line : text.split("\n")) {
            String s = line.trim();
            if (s.startsWith(prefix)) {
                return s.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    public static String md5Hex(byte[] data) {
        if (data == null) return "";
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] dig = md.digest(data);
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) {
                int v = b & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static String tag() {
        return TAG;
    }
}
