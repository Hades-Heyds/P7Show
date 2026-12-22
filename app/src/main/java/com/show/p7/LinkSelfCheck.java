package com.show.p7;

import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 链路自检（v2.2.25-beta3）。
 *
 * <p>只读下发一条短命令 {@code sh /data/p7assist/p7setup.sh v}（30 字节，单次 RPC），
 * 解析仪表侧返回的单行 KV：</p>
 *
 * <pre>
 * ok=1 cmd=verify sr=ok|part|none sr_miss=&lt;短名,》 mm=ok|part|none mm_miss=&lt;短名,》
 *                conf=0|1 mmconf=0|1 srfwd=0|1 syntax=ok|bad
 * </pre>
 *
 * <p>其中 {@code sr}/{@code mm} 分别表示 SR 取数链路与地图链路的实际部署状态：
 * {@code ok}=完整、{@code part}=存在但有缺失（缺失项见 *_miss）、{@code none}=不存在。</p>
 *
 * <p>约束：本类只读取状态，不写任何仪表自启文件、不改 SR 部署逻辑、不新增开机自启路径。</p>
 */
public final class LinkSelfCheck {

    private static final String TAG = "LinkSelfCheck";

    /** 短命令：31 字节，满足 ≤40 字节硬约束，且与 LinkScript 投送路径一致。 */
    private static final String CMD_VERIFY = "sh " + LinkCmd.SCRIPT + " v";

    public static final String STATE_OK = "ok";
    public static final String STATE_PART = "part";
    public static final String STATE_NONE = "none";
    public static final String STATE_UNKNOWN = "unknown";

    private LinkSelfCheck() {
    }

    /** 自检结果。 */
    public static final class R {
        public boolean ok = false;
        public String raw = "";
        public String err = "";
        /** SR 取数链路状态：ok / part / none / unknown */
        public String sr = STATE_UNKNOWN;
        /** 地图链路状态：ok / part / none / unknown */
        public String mm = STATE_UNKNOWN;
        public final List<String> srMiss = new ArrayList<String>(8);
        public final List<String> mmMiss = new ArrayList<String>(8);
        /**
         * 地图可显示性（beta19 / mmhttp5 脚本）：1=守护、取帧进程、帧文件合法、画面内容真的在变
         * 四环全部成立，也就是车机侧真的能看到会动的画面；0=文件可能齐但画面出不来或冻住；
         * -1=仪表脚本未提供该字段。
         */
        public int mmLive = -1;
        /**
         * 不可显示时的原因码：no_file / miss_file / boot_dead / grab_dead / base_bad / frame_frozen / pending。
         * frame_frozen 是 v36 新增：进程都在、帧文件也合法、n 还在涨，但内容指纹不变——
         * 也就是现场看到的「画面冻结很久才动一下」，旧版本没有任何原因码能表达这个状态。
         */
        public String mmWhy = "";
        /** 本次采样与上次的推流计数增量（-1=首次采样无法比较） */
        public int mmDelta = -1;
        /** mmboot 守护是否存活（1/0，原始字段） */
        public String mmRun = "";
        /** mmhttp5 取帧进程 pid 或 none */
        public String mmGrab = "";
    /** mgrab.sh 采集进程 pid（0 表示没在跑）。 */
        public int mmPid;
    /** 仪表上残留的旧链路（mmhttp5~12 / mmboot / mminstall）进程数。 */
        public int mmOld;
    /** 旧链路进程清单 {@code pid#ver#cmd,...}。 */
        public String mmOldList = "";
    /** 仪表上旧链路遗留文件数（脚本/pid/conf 等）。 */
        public int mmLegacyFiles;
    /** 旧链路遗留文件清单。 */
        public String mmLegacyList = "";
    /** 旧链路遗留日志数。 */
        public int mmLegacyLogs;
    /** mmlink.sh 是否在位（1/0）。 */
        public String mmSh = "none";
    /** mmlink.sh 语法校验（ok/bad/none）。 */
        public String mmSyn = "none";
    /** mgrab HTTP 端口（18080）。 */
        public String mmPort = "none";
        /** mmboot 守护锁 pid / none / stale */
        public String mmLock = "";
        /** push.log 中最后一条 PUSH 的累计计数（-1=无） */
        public int mmPush = -1;
        /** www/cur.jpg 距今秒数或 none */
        public String mmAge = "";
        /** 仪表侧 t 命令原始回包（cur/age/st/win/wb/lg），仅在帧出不来时补取。 */
        public String mmTail = "";
        /** 仪表侧 i 命令原始回包（vb/vm/vp/vc/ov），部署对账用。 */
        public String mmInfo = "";
        /** base.txt 有效性：ok / empty / none */
        public String mmBase = "";
        /** mmboot.log 末条启动结论：BOOT-OK / already-running / none */
        public String mmBoot = "";
        /** 仪表脚本给出的原因码（与 mmWhy 同源，旧脚本为 none） */
        public String mmHint = "";
        /**
         * 画面内容指纹（v36 新增）：mmhttp5.log 末条 STAT 的 md5。
         * 这是唯一能区分「一直在写文件」和「写出的是新画面」的依据——
         * 冻结现场 n 在涨、cur.jpg 的 mtime 也一直新鲜，只有 md5 是恒定的。
         * 注意（v2.2.26）：md5=none 有两种完全不同的含义——
         * ① 取帧脚本是旧版，压根不输出该字段；② 脚本是新版但没有 cur.jpg 可算指纹。
         * 旧代码把 ② 也当成 ①，于是「一帧都没抓到」被报成「脚本是旧版」，现场排查方向被带偏。
         * 现在两者用 mmVer 区分：ver= 缺失才是旧版。
         */
        public String mmMd5 = "";
        /** 取帧脚本版本（STAT 行的 ver= 字段；空串/none=旧版脚本，不提供内容指纹能力） */
        public String mmVer = "";
        /**
         * 取帧产出与卡点计数（v3.2 新增，全部取 mmhttp5.log 末条 STAT）：
         * mmN = 累计落帧数、mmWait = 等链头累计、mmRescan = 重定位累计、mmFail = 落帧失败累计。
         * 这组数字是「帧为什么不产出」的唯一直接证据：
         * n=0 且 wait 很大 → 上游 ECluster 一直没有可推进的新记录（不是写盘失败，也不该重装）；
         * n>0 而 fail 在涨 → 落盘环节出错；
         * rescan 持续增长 → 游标反复重定位，说明链头判据没对上。
         */
        public int mmN = -1;
        public int mmWait = -1;
        public int mmFail = -1;
        public int mmRescan = -1;
        /** 内容是否在变：1=已变 / 0=未变（冻结）/ -1=无新采样或不可比 */
        public int mmMd5Chg = -1;
        /** 末条 STAT 的帧 tick（-1=取帧脚本不提供） */
        public int mmTick = -1;
        /** cur.jpg 字节数（none=无文件） */
        public String mmFrame = "";
        /**
         * SR 取数进程运行态（v36 新增）：running / stopped / absent。
         * 文件齐不等于在跑——只报 sr=ok 而不知道进程活没活，等于没说出 SR 的真实状况。
         */
        public String srRun = "";
        /** SR 取数进程 pid（0/none=未运行） */
        public String srPid = "";
        /** SR 目标地址（取 /data/sr/port，缺省回落到配置的 PEER） */
        public String srPeer = "";
        /**
         * v2.2.30：/data/sr 下 SR 残留件数（仪表回 sr_left_cnt）。
         * -1 = 仪表脚本没提供该字段。前端「SR 脚本不完整，剩余 N 件」要用它，
         * 缺了只能显示「缺件清单未给」，用户看不出还差多少。
         */
        public int srLeftCnt = -1;
        /** v2.2.30：SR 应清理总件数（仪表回 sr_total），-1=未提供 */
        public int srTotal = -1;
        /** v2.2.30：1=/data/sr 已彻底清空（仪表回 sr_clean），0=仍有残留，-1=未提供 */
        public int srClean = -1;
        public boolean conf = false;
        public boolean mmconf = false;
        public boolean srfwd = false;
        public boolean syntaxOk = true;
        /** 回包是否被截断（partial） */
        public boolean truncated = false;
        public long ms = 0L;

        /** SR 部署完整性（只讲文件齐不齐）。 */
        public String srLabel() {
            return label(sr, srMiss);
        }

        /** 仪表是否给出了 SR 运行态字段（v36 起才有 sr_run）。 */
        public boolean srRuntimeKnown() {
            return srRun != null && srRun.length() > 0 && !"none".equals(srRun);
        }

        /**
         * SR 链路完整标签 = 部署齐不齐 + 取数进程活不活。
         * v36 起自检要「每次完整提示 SR 状况」，只报文件齐不齐不够：
         * 文件齐但 srfwd 没跑，取数一样是断的，界面却显示「完整」。
         */
        public String srFullLabel() {
            if (STATE_UNKNOWN.equals(sr)) {
                return label(sr, srMiss);
            }
            String deploy = label(sr, srMiss);
            if (!srRuntimeKnown()) {
                return deploy + "（仪表脚本未提供运行态字段，无法确认取数是否在跑）";
            }
            if ("running".equals(srRun)) {
                String pid = (srPid != null && srPid.length() > 0 && !"0".equals(srPid)) ? srPid : "";
                return deploy + "，取数进程在跑" + (pid.length() > 0 ? "（pid " + pid + "）" : "");
            }
            if ("absent".equals(srRun)) {
                return deploy + "，取数进程未启动";
            }
            return deploy + "，取数进程已退出（文件在但没人跑取数）";
        }

        /**
         * 地图链路标签。v36 起「地图是否可显示」由仪表运行态决定，部署完整性只是其中一环：
         * 文件齐但 mmhttp5 已死 / 帧文件非法 / 供帧停滞时，这里必须直说「无法显示 + 具体卡在哪」，
         * 而不是继续显示「完整」，避免把「投送成功」误当「地图能用」。
         */
        public String mmLabel() {
            if (STATE_UNKNOWN.equals(mm)) {
                return label(mm, mmMiss);
            }
            String deploy = label(mm, mmMiss);
            if (!mmRuntimeKnown()) {
                return deploy + "（仪表脚本未提供运行态字段，无法确认能否显示）";
            }
            if (mmLive == 1) {
                if (mmMd5Degraded()) {
                    return "可显示（" + deploy + "，守护/取帧/帧文件正常、计数在增；"
                            + "但取帧脚本未提供内容指纹，无法确认画面是否冻在同一张图上）";
                }
                if (mmMd5Chg == 1) {
                    return "可显示（" + deploy + "，守护/取帧/帧文件均正常，画面内容在变，md5=" + mmMd5 + "）";
                }
                // mm_live=1 但只有一次采样：仪表是靠 n 增长给的结论，而冻结时 n 也会涨。
                // 这种情况必须标成「待二次确认」，不能跟着仪表说画面一定在动。
                return "可显示（" + deploy + "，守护/取帧/帧文件正常、计数在增；"
                        + "本次没有两次可比的内容指纹，画面是否真的在动需再自检一次确认）";
            }
            if ("pending".equals(mmWhy)) {
                return "正在起流：" + mmWhyText();
            }
            return "无法显示：" + mmWhyText();
        }

        /** 仪表是否给出了运行态字段（v36 起才有 mm_live）。 */
        public boolean mmRuntimeKnown() {
            return mmLive == 0 || mmLive == 1;
        }

        /**
         * 取帧脚本是否为不带内容指纹的旧版。此时冻结判据已降级为计数级，
         * 调用方必须把「无法确认是否冻结」显式说明，不能让降级悄悄发生。
         */
        public boolean mmMd5Degraded() {
            // v2.2.26 修正：原判据用 md5 的值判断脚本新旧，这是错的。
            // mmhttp5.sh v3 的 MD5V 只对「已存在的 cur.jpg」求值，没有帧时同样输出 md5=none。
            // 于是现场「一帧都没抓到」被译成「取帧脚本为旧版」，把排查方向直接带偏。
            // 正确判据是脚本有没有声明内容指纹能力（STAT 行的 ver= 字段）。
            return mmVer == null || mmVer.length() == 0 || "none".equals(mmVer);
        }

        /**
         * 取帧脚本是新版，但当前没有帧可算指纹（cur.jpg 从未落盘）。
         * 这与「脚本旧版」是两件事：前者是取帧链路没产出，后者是判据能力缺失。
         */
        public boolean mmMd5NoFrame() {
            if (mmMd5Degraded()) {
                return false;
            }
            return mmMd5 == null || mmMd5.length() == 0 || "none".equals(mmMd5);
        }

        /** 把 mm_why 原因码翻成可操作的中文，每个码对应一个具体卡点。 */
        public String mmWhyText() {
            String why = mmWhy == null ? "" : mmWhy;
            if ("pending".equals(why)) {
                return "刚启动，cur.jpg 尚未落盘、供帧计数还没有基线，稍后刷新即可";
            }
            if ("no_file".equals(why)) {
                // v2.2.26：移除链路之后 mm_files=0 是本该如此的空态，不是「自检失败」。
                // 原文案「地图组件未部署，先执行部署地图」被状态行渲染成红色失败，误导现场。
                return "仪表侧未安装地图链路（mm_files=0），这是移除后的空态；需要看图时点「部署地图」";
            }
            if ("miss_file".equals(why)) {
                return "地图组件投送不完整（缺 " + join(mmMiss) + "），未进入运行阶段";
            }
            if ("boot_dead".equals(why)) {
                // v2.2.25-beta30（mm7）：新链路无守护进程，mmboot 已下线，此码仅作历史兼容。
                return "mgrab 链路没有守护进程（新链路不依赖 mmboot），取帧进程需由 app 开关拉起";
            }
            if ("grab_dead".equals(why)) {
                return "mgrab 取帧进程未运行（脚本在位但 pid 文件为空），点「地图部署」或开关重新拉起";
            }
            if ("base_bad".equals(why)) {
                // HTTP 方案没有共享内存基址这一步，base 判据已改为「落盘帧是否合法」：
                // 尺寸必须落在 1000~60000 字节（与 mmhttp5.sh 的 MIN_LEN/MAX_LEN 同口径）。
                String fr = orNone(mmFrame);
                if ("none".equals(fr)) {
                    // v2.2.26：把「从来没有帧」和「有帧但尺寸非法」分开说。
                    // 现场 n=0 且 tick 有值，说明脚本读到了链头却一步也没推进——
                    // 落帧循环每轮都在「链头未就绪」分支空转，不是写盘写坏了。
                    String tail;
                    if (mmMd5Degraded()) {
                        // 旧版脚本只认「链上的下一条记录」，地图静止时上游不写新记录就永远不落帧，
                        // 首帧永远不会出现。这不是部署失败，也不是取帧进程死了，升级脚本即可。
                        tail = "。取帧脚本是旧版（ver=" + orNone(mmVer)
                                + "），只认「下一条新记录」，画面静止时永远不落帧"
                                + "——部署 2.2.25-beta21 及以上版本的取帧脚本（具备首帧直取）即可解决";
                    } else {
                        tail = "。取帧脚本已是新版（ver=" + orNone(mmVer)
                                + "），首帧直取也失败了，说明读 " + "/dev/shm/carservice/ECluster 共享内存失败"
                                + "（记录头校验不过或字节数不符），查取帧日志里的 PRIME 行";
                    }
                    return "取帧进程在跑，但 cur.jpg 从未落盘（n=" + mmN + "，wait=" + mmWait
                            + "，rescan=" + mmRescan + "，fail=" + mmFail
                            + "，tick=" + mmTick + "）" + tail;
                }
                return "帧文件不可用（cur.jpg 大小 " + fr
                        + " B，超出 1000~60000 B 合法区间），取帧脚本没有写出完整 JPEG";
            }
            if ("push_stalled".equals(why)) {
                // v2.2.26：原文案「仪表 httpd 没有刷新 cur.jpg，车机拉到的还是旧帧」是无据断言。
                // check 只回「进程在不在、端口听没听」，这三样都正常时它看不到 mgrab 内部卡点，
                // 于是把锅一律扣给 httpd。现在改成先取仪表实测（t 命令）再下结论。
                return "供帧停滞（n=" + mmPush + "，Δ=" + mmDelta + "，cur.jpg "
                        + ageText() + "）" + tailText() + infoText();
            }
            if ("frame_frozen".equals(why)) {
                // 现场症状就是这一条：进程全在、n 还在涨、mtime 也新鲜，但落盘的一直是同一张旧图。
                // 判据只能是内容指纹，所以这里必须把 md5 和 tick 一起摆出来，便于现场取证。
                return "画面冻结（守护与取帧都在跑，帧文件也合法，但内容指纹没变：md5="
                        + orNone(mmMd5) + "，tick=" + mmTick + "，n=" + mmPush + "（Δ" + mmDelta + "）"
                        + "）。n 在涨只是把同一张旧图重写了一遍，车机拉到的始终是同一帧";
            }
            if (why.length() == 0 || "ok".equals(why)) {
                return "运行态待确认（仪表未给出原因码）";
            }
            return "原因码 " + why;
        }

        /**
         * 把仪表 t 命令的实测摊成一句人话：卡在哪一步、文件到没到、mgrab.log 怎么说。
         *
         * <p>原则是不臆测：取不到回包就直说「无法判定」，不再造一条没有证据的归因。
         */
        private String tailText() {
            if (mmTail == null || mmTail.length() == 0 || "none".equals(mmTail)) {
                return "；仪表取证未取回（t 命令无回包），无法判定卡点";
            }
            Map<String, String> m = new HashMap<String, String>();
            String[] ps = mmTail.split("\\s+");
            for (int i = 0; i < ps.length; i++) {
                int eq = ps[i].indexOf('=');
                if (eq > 0) {
                    m.put(ps[i].substring(0, eq), ps[i].substring(eq + 1));
                }
            }
            String cur = "1".equals(m.get("cur")) ? "有" : "无";
            String ageRaw = m.get("age");
            String ageTxt = (ageRaw == null || "-1".equals(ageRaw)) ? "取不到 mtime" : (ageRaw + " 秒");
            String cbTxt = "none".equals(orNone(m.get("cb")))
                    ? "帧长未知" : (orNone(m.get("cb")) + " B");
            String ckRaw = orNone(m.get("ck"));
            String ckTxt = "none".equals(ckRaw) ? "指纹取不到" : ckRaw;
            String st = "1".equals(m.get("st")) ? "有" : "无";
            String win = "1".equals(m.get("win"))
                    ? ("有 " + orNone(m.get("wb")) + " B") : "无";
            String lg = orNone(m.get("lg")).replace('_', ' ');
            // beta24：出帧层 nc 状态有专用字段 ne=（不会被采集日志冲掉）；
            // 兼容旧脚本没有 ne、只在 lg 末行留 "nc rc=" 的情况。
            String ne = orNone(m.get("ne")).replace('_', ' ');
            String ncNote = "";
            if (!"none".equals(ne) && !"OK".equals(ne)) {
                ncNote = "；出帧层异常 ne=「" + ne + "」——卡点在 nc 起 HTTP，不在抓帧";
            } else if (lg.contains("nc rc=") || lg.contains("NCFAIL") || lg.contains("nc not found")) {
                ncNote = "；出帧层自报异常，卡点在 nc 起 HTTP，不在抓帧";
            }
            return "；仪表实测：cur.jpg " + cur + "（" + cbTxt + "，" + ageTxt
                    + "，指纹 " + ckTxt + "），state " + st
                    + "，win.bin " + win + "，mgrab.log 末行「" + lg + "」" + ncNote;
        }

        /**
         * 部署对账：正在跑的脚本是哪一份、参数是多少、有没有被环境变量改写。
         *
         * <p>这段是给「同一份脚本，测试端能跑通、我这边不行」准备的——先证明两边跑的是
         * 同一份文件、同一套参数，再谈别的。取不到就不写，不造结论。
         */
        private String infoText() {
            if (mmInfo == null || mmInfo.length() == 0) {
                return "";
            }
            Map<String, String> m = new HashMap<String, String>();
            String[] ps = mmInfo.split("\\s+");
            for (int i = 0; i < ps.length; i++) {
                int eq = ps[i].indexOf('=');
                if (eq > 0) {
                    m.put(ps[i].substring(0, eq), ps[i].substring(eq + 1));
                }
            }
            if (m.get("ok") == null) {
                return "";
            }
            String ov = "1".equals(m.get("ov"))
                    ? "进程带自定义环境变量，实际参数不是脚本缺省那套"
                    : "进程无自定义环境变量，实际参数即脚本缺省";
            String ver = orNone(m.get("ver"));
            String rver = orNone(m.get("rver"));
            String verText;
            if ("none".equals(ver) || "none".equals(rver)) {
                verText = "无版本标记（旧脚本，不做版本对账）";
            } else if (ver.equals(rver)) {
                verText = "脚本与运行进程同版（" + ver + "）";
            } else {
                verText = "脚本已换版但进程仍跑旧版（脚本 " + ver + " / 进程 " + rver
                        + "），点「运行」会自动按新脚本重启进程";
            }
            return "；部署对账：mgrab.sh " + orNone(m.get("vb")) + " B / md5 "
                    + orNone(m.get("vm")) + "，脚本缺省 PORT=" + orNone(m.get("vp"))
                    + " PROC=" + orNone(m.get("vc")) + "，" + ov + "；版本对账：" + verText;
        }

        private String ageText() {
            if (mmAge == null || mmAge.length() == 0 || "none".equals(mmAge)) {
                return "缺失（从未落盘，说明没抓到过帧）";
            }
            return mmAge + " 秒未更新";
        }

        private static String orNone(String v) {
            return v == null || v.length() == 0 ? "none" : v;
        }

        private static String join(List<String> list) {
            if (list == null || list.isEmpty()) {
                return "无";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append('、');
                }
                sb.append(list.get(i));
            }
            return sb.toString();
        }

        private static String label(String st, List<String> miss) {
            String base;
            if (STATE_OK.equals(st)) {
                base = "完整";
            } else if (STATE_NONE.equals(st)) {
                base = "不存在";
            } else if (STATE_PART.equals(st)) {
                base = "存在但有缺失";
            } else {
                base = "未知（仪表脚本过旧或无回包）";
            }
            if (miss == null || miss.isEmpty()) {
                return base;
            }
            StringBuilder sb = new StringBuilder(base).append("，缺失：");
            for (int i = 0; i < miss.size(); i++) {
                if (i > 0) {
                    sb.append('、');
                }
                sb.append(miss.get(i));
            }
            return sb.toString();
        }

        /** 一行摘要，供部署页状态行直接使用。SR 与地图两侧都必须出现，且各自带上运行态。 */
        public String summary() {
            if (!ok) {
                return "自检失败：" + (err.length() > 0 ? err : "未知原因");
            }
            return "SR 链路 " + srFullLabel() + "；地图 " + mmLabel();
        }

        /** SR 取数进程状态的中文说法。 */
        public String srRunText() {
            if ("running".equals(srRun)) {
                return "在跑";
            }
            if ("absent".equals(srRun)) {
                return "未启动";
            }
            return "已退出";
        }

        /** 地图画面内容判定的中文结论（含降级说明）。 */
        private String mmContentText() {
            if (mmMd5Degraded()) {
                return "取帧脚本未提供内容指纹（无 ver 字段），冻结判据已降级为计数级，无法确认画面是否冻住";
            }
            if (mmMd5NoFrame()) {
                return "取帧脚本已是新版（ver=" + mmVer + "），但 cur.jpg 从未落盘、没有内容指纹可算——"
                        + "这不是脚本版本问题，是根本没有抓到帧";
            }
            if (mmMd5Chg == 1) {
                return "内容在变，画面是活的";
            }
            if (mmMd5Chg == 0) {
                return "内容未变，画面冻在同一张旧图上";
            }
            return "本次只有一次可比的内容指纹（刚起流、刚改版，或只静止了一次），再点一次自检即可判定画面是否冻结";
        }

        /** 多行中文报告，供部署页日志框逐行落地。 */
        public List<String> report() {
            List<String> lines = new ArrayList<String>(8);
            if (!ok) {
                lines.add("链路自检失败：" + (err.length() > 0 ? err : "未知原因"));
                if (raw != null && raw.length() > 0) {
                    lines.add("仪表回包：" + raw);
                }
                return lines;
            }
            lines.add("SR 取数链路：" + srFullLabel() + "（车友方案 11 件，落位 /data/sr）");
            // beta71：链路部署页只保留 SR 链路，自检结论也只讲 SR，地图字段一律不再输出。
            if (srMiss != null && !srMiss.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < srMiss.size(); i++) {
                    if (i > 0) {
                        sb.append('、');
                    }
                    sb.append(srMiss.get(i));
                }
                lines.add("SR 缺失文件（" + srMiss.size() + " 件）：" + sb);
            } else {
                lines.add("SR 文件：" + srLabel());
            }
            if (srRuntimeKnown()) {
                lines.add("SR 运行态：取数进程" + srRunText() + "（pid " + orNone(srPid)
                        + "）；目标地址 " + orNone(srPeer));
            } else {
                lines.add("SR 运行态：仪表未回传运行态字段，无法确认取数进程是否在跑");
            }
            lines.add("脚本语法：" + (syntaxOk ? "全部通过" : "存在语法错误（见缺失项 *_syntax）"));
            if (truncated) {
                lines.add("注意：仪表回包被截断（partial=true），缺失项可能不完整");
            }
            return lines;
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(512);
            sb.append('{');
            sb.append("\"ok\":").append(ok);
            sb.append(",\"sr\":\"").append(SrChejiDeployer.jsonEsc(sr)).append('"');
            sb.append(",\"sr_label\":\"").append(SrChejiDeployer.jsonEsc(srLabel())).append('"');
            sb.append(",\"sr_full_label\":\"").append(SrChejiDeployer.jsonEsc(srFullLabel())).append('"');
            sb.append(",\"sr_run\":\"").append(SrChejiDeployer.jsonEsc(srRun)).append('"');
            sb.append(",\"sr_pid\":\"").append(SrChejiDeployer.jsonEsc(srPid)).append('"');
            sb.append(",\"sr_peer\":\"").append(SrChejiDeployer.jsonEsc(srPeer)).append('"');
            sb.append(",\"sr_miss\":").append(arr(srMiss));
            // v2.2.30：前端「SR 脚本不完整，剩余 N 件」「已彻底清空」依赖这三个字段
            sb.append(",\"sr_left_cnt\":").append(srLeftCnt);
            sb.append(",\"sr_total\":").append(srTotal);
            sb.append(",\"sr_clean\":").append(srClean);
            sb.append(",\"mm\":\"").append(SrChejiDeployer.jsonEsc(mm)).append('"');
            sb.append(",\"mm_label\":\"").append(SrChejiDeployer.jsonEsc(mmLabel())).append('"');
            sb.append(",\"mm_miss\":").append(arr(mmMiss));
            sb.append(",\"mm_live\":").append(mmLive);
            sb.append(",\"mm_why\":\"").append(SrChejiDeployer.jsonEsc(mmWhy == null ? "" : mmWhy)).append('"');
            sb.append(",\"mm_why_text\":\"").append(SrChejiDeployer.jsonEsc(mmRuntimeKnown() ? mmWhyText() : "")).append('"');
            sb.append(",\"mm_delta\":").append(mmDelta);
            sb.append(",\"mm_run\":\"").append(SrChejiDeployer.jsonEsc(mmRun)).append('"');
            sb.append(",\"mm_grab\":\"").append(SrChejiDeployer.jsonEsc(mmGrab)).append('"');
            sb.append(",\"mm_pid\":").append(mmPid);
            sb.append(",\"mm_old\":").append(mmOld);
            sb.append(",\"mm_oldlist\":\"").append(SrChejiDeployer.jsonEsc(mmOldList)).append('"');
            sb.append(",\"mm_legacy_files\":").append(mmLegacyFiles);
            sb.append(",\"mm_legacy_list\":\"").append(SrChejiDeployer.jsonEsc(mmLegacyList)).append('"');
            sb.append(",\"mm_legacy_logs\":").append(mmLegacyLogs);
            sb.append(",\"mm_sh\":\"").append(SrChejiDeployer.jsonEsc(mmSh)).append('"');
            sb.append(",\"mm_syn\":\"").append(SrChejiDeployer.jsonEsc(mmSyn)).append('"');
            sb.append(",\"mm_port\":\"").append(SrChejiDeployer.jsonEsc(mmPort)).append('"');
            sb.append(",\"mm_push\":").append(mmPush);
            sb.append(",\"mm_md5\":\"").append(SrChejiDeployer.jsonEsc(mmMd5)).append('"');
            sb.append(",\"mm_ver\":\"").append(SrChejiDeployer.jsonEsc(mmVer)).append('"');
            sb.append(",\"mm_n\":").append(mmN);
            sb.append(",\"mm_wait\":").append(mmWait);
            sb.append(",\"mm_fail\":").append(mmFail);
            sb.append(",\"mm_rescan\":").append(mmRescan);
            sb.append(",\"mm_md5_chg\":").append(mmMd5Chg);
            sb.append(",\"mm_md5_degraded\":").append(mmMd5Degraded());
            sb.append(",\"mm_tick\":").append(mmTick);
            sb.append(",\"mm_frame\":\"").append(SrChejiDeployer.jsonEsc(mmFrame)).append('"');
            sb.append(",\"mm_age\":\"").append(SrChejiDeployer.jsonEsc(mmAge)).append('"');
            sb.append(",\"conf\":").append(conf);
            sb.append(",\"mmconf\":").append(mmconf);
            sb.append(",\"srfwd\":").append(srfwd);
            sb.append(",\"syntax_ok\":").append(syntaxOk);
            sb.append(",\"truncated\":").append(truncated);
            sb.append(",\"ms\":").append(ms);
            sb.append(",\"summary\":\"").append(SrChejiDeployer.jsonEsc(summary())).append('"');
            sb.append(",\"report\":").append(arr(report()));
            sb.append(",\"err\":\"").append(SrChejiDeployer.jsonEsc(err)).append('"');
            sb.append(",\"raw\":\"").append(SrChejiDeployer.jsonEsc(raw)).append('"');
            sb.append('}');
            return sb.toString();
        }

        private static String arr(List<String> list) {
            StringBuilder sb = new StringBuilder(64);
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append('"').append(SrChejiDeployer.jsonEsc(list.get(i))).append('"');
            }
            return sb.append(']').toString();
        }
    }

    /** 执行一次链路自检（同步，调用方需放在工作线程）。 */
    public static R run() {
        R r = new R();
        long t0 = System.currentTimeMillis();
        try {
            // beta36 r18：链路自检是用户显式操作，先复位 30510 熔断锁（不自动重试，只放行本次自检）
            MeterRpc.rearm();
            LinkCmd.R c = LinkCmd.execShort(CMD_VERIFY);
            r.ms = System.currentTimeMillis() - t0;
            if (c == null) {
                r.err = "短命令未下发（长度/串联校验未通过）";
                return r;
            }
            r.raw = c.out == null ? "" : c.out.trim();
            r.truncated = c.partial;
            if (r.raw.length() == 0) {
                r.err = "仪表无回包" + (c.err != null && c.err.length() > 0 ? ("：" + c.err) : "");
                return r;
            }
            parseInto(r);
            // v2.2.25-beta30（mm7）：小地图链路已迁到独立脚本 mmhttp12.sh（FTP 2221 部署 /
            // 30510 拉起 / HTTP 9999 取帧），p7setup.sh 的 mm_* 字段在新链路下恒为空态，
            // 直接拿它做结论会报「未部署」。这里用 Mm7 的实时状态覆盖，保证自检说实话。
            mergeMm7(r);
        } catch (Throwable t) {
            r.ms = System.currentTimeMillis() - t0;
            r.err = String.valueOf(t);
            Log.w(TAG, "self check failed: " + t);
        }
        return r;
    }

    /**
     * v2.2.25-beta30（mm7）：用 Mm7 的运行态覆盖 {@code v} 里的地图字段。
     *
     * <p>小地图链路已从 p7setup.sh 内嵌的 mmhttp5.sh 迁到独立脚本 mmhttp12.sh，
     * 部署/拉起/取帧全部由 app 侧 Mm7 完成，p7setup.sh 只认旧三件（mmhttp5.sh /
     * mmboot.sh / mmconf），在新链路下它的 mm_state 恒为 clean、mm_files 恒为 0，
     * 直接采信会得出「仪表侧未安装地图链路」的错误结论，把现场带去重装。
     *
     * <p>因此凡是跟地图有关的字段，一律以 Mm7.statusText() 为准；SR 字段仍走
     * p7setup.sh 的回包，两者互不覆盖。
     */
    /** 空值统一显示 none。 */
    private static String nz(String v) {
        return v == null || v.length() == 0 ? "none" : v;
    }

    static void mergeMm7(R r) {
        String out;
        try {
            out = Mm7.statusText();
        } catch (Throwable t) {
            Log.w(TAG, "mm7 status failed: " + t);
            return;
        }
        if (out == null || out.length() == 0) {
            return;
        }
        Map<String, String> kv = new HashMap<String, String>();
        String[] parts = out.split("\\s+");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            int eq = p.indexOf('=');
            if (eq > 0) {
                kv.put(p.substring(0, eq), p.substring(eq + 1));
            }
        }
        int files = parseInt(kv.get("mm_files"), 0);
        int proc = parseInt(kv.get("mm_proc"), 0);
        int mmpid = parseInt(kv.get("mmpid"), 0);

        // 部署完整性只看脚本在不在；能不能看图由 mmLive / mmWhy 决定
        if (files <= 0) {
            r.mm = STATE_NONE;
        } else {
            r.mm = proc > 0 ? STATE_OK : STATE_PART;
        }
        r.mmMiss.clear();
        r.mmconf = files > 0;

        // 新链路没有守护进程、没有共享内存基址、没有 STAT 行可算内容指纹
        r.mmRun = "";
        r.mmLock = "none";
        r.mmBoot = "none";
        r.mmBase = "mgrab";
        r.mmGrab = mmpid > 0 ? String.valueOf(mmpid) : "none";
        r.mmPid = mmpid;
        r.mmOld = parseInt(kv.get("mm_old"), 0);
        r.mmOldList = nz(kv.get("mm_oldlist"));
        r.mmLegacyFiles = parseInt(kv.get("mm_legacy_files"), 0);
        r.mmLegacyList = nz(kv.get("mm_legacy_list"));
        r.mmLegacyLogs = parseInt(kv.get("mm_legacy_logs"), 0);
        r.mmSh = nz(kv.get("mm_sh"));
        r.mmSyn = nz(kv.get("mm_syn"));
        r.mmPort = nz(kv.get("mm_port"));
        r.mmVer = "mgrab";
        r.mmMd5 = "none";
        r.mmMd5Chg = -1;
        r.mmTick = -1;
        r.mmN = -1;
        r.mmWait = -1;
        r.mmFail = -1;
        r.mmRescan = -1;

        String why = kv.get("mm_why");
        r.mmWhy = (why == null || "none".equals(why)) ? "" : why;
        r.mmLive = parseInt(kv.get("mm_live"), -1);
        r.mmHint = ((kv.get("mm_hint") == null ? "" : kv.get("mm_hint")).replace('_', ' '));
        r.mmAge = kv.get("mm_age") == null ? "none" : kv.get("mm_age");
        r.mmPush = parseInt(kv.get("mm_push"), -1);
        r.mmDelta = parseInt(kv.get("mm_delta"), -1);
        r.mmFrame = kv.get("len") == null ? "none" : kv.get("len");

        // 帧出不来时补一次仪表取证（t，≤40 字节）：check 只回「进程在不在、端口听没听」，
        // 卡在哪一步只有 mgrab.log 知道。只在失败态取，正常态不增加任何 RPC。
        String w = r.mmWhy == null ? "" : r.mmWhy;
        if ("push_stalled".equals(w) || "base_bad".equals(w) || "grab_dead".equals(w)) {
            try {
                r.mmTail = Mm7.tail();
                r.mmInfo = Mm7.info();
            } catch (Throwable t) {
                Log.w(TAG, "mm7 tail failed: " + t);
            }
        }
    }

    /** 解析 {@code v} 子命令的单行 KV，写入结果对象。 */
    static void parseInto(R r) {
        Map<String, String> kv = new HashMap<String, String>();
        String[] parts = r.raw.split("\\s+");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            int eq = p.indexOf('=');
            if (eq > 0) {
                kv.put(p.substring(0, eq), p.substring(eq + 1));
            }
        }
        if (!"1".equals(kv.get("ok")) || !"verify".equals(kv.get("cmd"))) {
            r.err = "仪表未返回自检格式（回包：" + brief(r.raw) + "）";
            return;
        }
        r.ok = true;
        r.sr = norm(kv.get("sr"));
        r.mm = norm(kv.get("mm"));
        r.srMiss.clear();
        r.mmMiss.clear();
        splitCsv(r.srMiss, kv.get("sr_miss"));
        splitCsv(r.mmMiss, kv.get("mm_miss"));
        r.conf = "1".equals(kv.get("conf"));
        r.mmconf = "1".equals(kv.get("mmconf"));
        r.srfwd = "1".equals(kv.get("srfwd"));
        r.syntaxOk = !"bad".equals(kv.get("syntax"));
    // v36 运行态字段：旧脚本（<=beta15）没有这些键，解析结果保持 -1/空，标签会显式提示「无法确认」
    r.mmRun = sv(kv.get("mm_run"));
    r.mmGrab = sv(kv.get("mm_grab"));
    r.mmLock = sv(kv.get("mm_lock"));
    r.mmBase = sv(kv.get("mm_base"));
    r.mmBoot = sv(kv.get("mm_boot"));
    r.mmHint = sv(kv.get("mm_hint"));
    r.mmAge = sv(kv.get("mm_age"));
    r.mmPush = parseInt(kv.get("mm_push"), -1);
    r.mmDelta = parseInt(kv.get("mm_delta"), -1);
    r.mmWhy = kv.get("mm_why") == null ? "" : kv.get("mm_why");
    r.mmLive = parseInt(kv.get("mm_live"), -1);
    // v36 内容级字段：md5 与 tick 是判定「画面冻住」的唯一依据，md5chg 由仪表侧两次采样比对得出
    r.mmMd5 = sv(kv.get("mm_md5"));
    r.mmVer = sv(kv.get("mm_ver"));
    r.mmN = parseInt(kv.get("mm_n"), -1);
    r.mmWait = parseInt(kv.get("mm_wait"), -1);
    r.mmFail = parseInt(kv.get("mm_fail"), -1);
    r.mmRescan = parseInt(kv.get("mm_rescan"), -1);
    r.mmMd5Chg = parseInt(kv.get("mm_md5chg"), -1);
    r.mmTick = parseInt(kv.get("mm_tick"), -1);
    r.mmFrame = sv(kv.get("mm_frame"));
    // v36 SR 运行态：部署齐不等于取数在跑，两侧都要报
    r.srRun = sv(kv.get("sr_run"));
    r.srPid = sv(kv.get("sr_pid"));
    r.srPeer = sv(kv.get("sr_peer"));
    // v2.2.30：/data/sr 残留件数与总量 —— 「脚本不完整」要能报还差几件，「清除干净」要能核对 0/N
    r.srLeftCnt = parseInt(kv.get("sr_left_cnt"), -1);
    r.srTotal = parseInt(kv.get("sr_total"), -1);
    r.srClean = parseInt(kv.get("sr_clean"), -1);
        // v2.2.30：SR 与地图的「未知」必须分开判。原来只要任一侧缺分级字段，就把两侧一起抹成
        // unknown 并塞 err —— 链路部署页现在只跑 SR，仪表没投地图脚本（mm=none）时不该影响 SR，
        // 而地图侧旧字段缺失也不该把已经拿到的 sr=ok / sr_run 一起作废，否则自检只会说「未知」。
        if (STATE_UNKNOWN.equals(r.sr)) {
            // 老脚本（v2.2.25-beta2 及以前）只输出 conf/mmconf/srfwd/syntax/miss，没有 sr 分级字段
            r.srMiss.clear();
            r.err = "仪表脚本为旧版本（v 子命令不含 sr 分级字段），请先在链路部署页点「SR 部署」更新 p7setup.sh 后重试自检";
        }
        if (STATE_UNKNOWN.equals(r.mm)) {
            r.mmMiss.clear();
            // 地图侧结论不参与 SR 判定，只在没有更重要的错误时补一句说明
            if (r.err == null || r.err.length() == 0) {
                r.err = "仪表脚本不含地图分级字段（mm），地图侧无法判定；SR 侧结论仍以 sr 字段为准";
            }
        }
    }

    private /**
 * 守护是否存活。旧脚本没有 mm_lock 时退回 mm_run（beta15 及以前由 run_state 给出 1/0），
 * 两者都没有则视为未知（返回 false 并让标签走「无法确认」分支）。
 */
static String sv(String v) {
    return v == null ? "" : v;
}

static boolean mmAnyAlive(String lock, String run) {
    if (lock != null && lock.length() > 0 && !"none".equals(lock) && !"stale".equals(lock)) {
        return true;
    }
    return "1".equals(run);
}

static int parseInt(String v, int def) {
    if (v == null || v.length() == 0) {
        return def;
    }
    try {
        return Integer.parseInt(v.trim());
    } catch (Throwable t) {
        return def;
    }
}

static String norm(String v) {
        if (STATE_OK.equals(v) || STATE_PART.equals(v) || STATE_NONE.equals(v)) {
            return v;
        }
        return STATE_UNKNOWN;
    }

    private static void splitCsv(List<String> out, String csv) {
        if (csv == null || csv.length() == 0) {
            return;
        }
        String[] items = csv.split(",");
        for (int i = 0; i < items.length; i++) {
            String s = items[i].trim();
            if (s.length() > 0) {
                out.add(s);
            }
        }
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\r', ' ').replace('\n', ' ').trim();
        return t.length() > 60 ? (t.substring(0, 60) + "…") : t;
    }
}
