package com.show.p7;

import android.content.Context;
import android.util.Log;


/**
 * 仪表侧历史链路进程清理（beta59 起统一走 mmlink.sh 短命令）。
 *
 * <p>现役小地图链路只有 mgrab.sh（{@code /data/local/tmp/mgrab.sh}，HTTP 18080 /frame.jpg）；
 * {@code mmhttp5~12.sh}、{@code mmboot.sh}、{@code mminstall.sh}、{@code mmconf} 等一律视为
 * 历史残留——它们会和 mgrab 抢写 {@code cur.jpg}，表现为画面打架或闪旧图。
 *
 * <p>做法：不再投送任何清理脚本，也不下发长命令，只发两条 30 字节以内的短命令：
 * <ul>
 *   <li>{@code sh /data/local/tmp/mmlink.sh c}：只读检测（现役进程 / 历史残留 / 旧文件日志）；</li>
 *   <li>{@code sh /data/local/tmp/mmlink.sh k}：先停 mgrab 再杀历史残留进程。</li>
 * </ul>
 * 仪表侧串行执行、立即回单行 KV，30510 通道不会被堵死。
 */
public final class LinkPurge {

    private static final String TAG = "P7LinkPurge";

    private LinkPurge() {
    }

    /** 清理结果。 */
    public static final class Result {
        public boolean ok;
        public boolean scan;
        public boolean deployed;
        public String deployNote = "";
        public int scanned;
        public int oldn;
        public int killed;
        public int fail;
        public int hdn;
        public int keep;
        public int newPid;
        public boolean keepOk;
        public String all = "";
        public String old = "";
        public String note = "";
        public String raw = "";
        public String msg = "";

        /** 是否真的清出了东西（供前端决定用「成功」还是「无残留」）。 */
        public boolean nothingToDo() {
            return ok && oldn == 0 && hdn == 0;
        }
    }

    /** 只检测。 */
    public static Result scan(Context ctx) {
        return run(ctx, true);
    }

    /** 检测并清理。 */
    public static Result purge(Context ctx) {
        return run(ctx, false);
    }

    private static Result run(Context ctx, boolean scan) {
        Result r = new Result();
        r.scan = scan;
        /*
         * beta59：清理进程不再投送任何清理脚本，也不再下发任何长命令。
         *
         *   只读检测 → sh /data/local/tmp/mmlink.sh c   （30 字节，回 mg/mgpid/port/old/files/logs）
         *   停进程   → sh /data/local/tmp/mmlink.sh k   （30 字节，先杀 mgrab 再杀历史 mmhttp*）
         *
         * 两条都是「一次 RPC 一条短命令」，仪表侧串行执行完立刻回包，
         * 不会像以前 ps|grep|awk 那种 900 字节长命令那样把 30510 通道堵死。
         */
        String out = scan ? Mm7.status() : Mm7.killAll();
        r.deployed = true;
        r.deployNote = "mmlink";
        r.raw = out == null ? "" : out.trim();
        if (r.raw.length() == 0) {
            r.ok = false;
            r.msg = "仪表未回包（30510 无输出，或 mmlink.sh 未到位——先点「链路自检」）";
            return r;
        }
        r.ok = "1".equals(kv(r.raw, "ok"));
        r.killed = num(kv(r.raw, "killed"));
        r.oldn = num(kv(r.raw, "old"));
        r.fail = r.oldn;                                  // 清完仍在的就是没杀掉的
        r.hdn = num(kv(r.raw, "files")) + num(kv(r.raw, "logs"));
        r.newPid = num(kv(r.raw, "mgpid"));
        r.keep = r.newPid;
        r.keepOk = r.newPid > 0;
        r.scanned = r.oldn + r.killed + (r.newPid > 0 ? 1 : 0);
        r.all = kv(r.raw, "oldlist");
        r.old = r.all;
        if ("-".equals(r.all) || "none".equals(r.all)) {
            r.all = "";
            r.old = "";
        }
        r.note = kv(r.raw, "state");
        if ("-".equals(r.note)) {
            r.note = "";
        }
        if (!r.ok) {
            r.msg = "仪表侧返回异常：" + r.raw;
        }
        Log.i(TAG, "purge scan=" + scan + " -> " + r.raw);
        return r;
    }

    /** 取 KV 单行里的某个字段值（list 字段本身不含空格）。 */
    private static String kv(String out, String key) {
        if (out == null || out.length() == 0) {
            return "";
        }
        String[] toks = out.split("\\s+");
        for (String t : toks) {
            int i = t.indexOf('=');
            if (i > 0 && key.equals(t.substring(0, i))) {
                return t.substring(i + 1);
            }
        }
        return "";
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }
}
