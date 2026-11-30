---
AIGC:
    Label: "1"
    ContentProducer: 001191440300708461136T1XGW3
    ProduceID: 82be59fe8c0c454d99e3059d89db290a_dba43ad3e74811f184bd52540072b1e8
    ReservedCode1: nUVT7YnUg2KitMIpQrL5t8f4qV45cMdn44jIULh2fNzQozKE0ueqSBe5um/2Or2QD8FhmL4Itb4DLY9LxiCVKMyVcR4gkkDnbnm9AmKFT+qLsduj+v60aj1wufAnBqnGLvhI+x+XXn0WvL9SXXoFr0H+DCWQ12XSZdmLS6PFlGxkmsaqOa+r1PNdIcQ=
    ContentPropagator: 001191440300708461136T1XGW3
    PropagateID: 82be59fe8c0c454d99e3059d89db290a_dba43ad3e74811f184bd52540072b1e8
    ReservedCode2: nUVT7YnUg2KitMIpQrL5t8f4qV45cMdn44jIULh2fNzQozKE0ueqSBe5um/2Or2QD8FhmL4Itb4DLY9LxiCVKMyVcR4gkkDnbnm9AmKFT+qLsduj+v60aj1wufAnBqnGLvhI+x+XXn0WvL9SXXoFr0H+DCWQ12XSZdmLS6PFlGxkmsaqOa+r1PNdIcQ=
---





# srbridge 二进制落位通道分析（开发端 → 仪表 /data/p7assist/probe/）

编写日期：2026-11-23　适用范围：P2 常驻客户端灰度（阶段 A~D）

## 0. 为什么不能沿用现有 App 内 FTP 部署器

`FtpSrDeployer.java` 对 `assets/sr_probe/` 下**所有**资源统一做 `SrProbeAssets.toLf()` 后 STOR，
目的是剥离 CRLF（仪表 sh 遇 CRLF 会报 not found）。这套逻辑对 ELF 二进制是破坏性的：
任意 0x0D 0x0A 字节对被改写即改变段偏移，二进制必坏。

结论：srbridge 二进制**不能**走现有 App 通道原样上传。要么给部署器加"二进制白名单"（改 Java 代码 + 发版），
要么走下面 A/B/C 三条独立通道。

## 1. 已验证的既有能力（本次核查结论）

| 能力 | 证据 | 对部署的意义 |
|---|---|---|
| FTP 支持二进制模式 | `FtpChannel.java` 文档注释：`TYPE I -> 200` | 手工或工具上传二进制可行 |
| FTP 只支持主动模式 | `FtpChannel` 注释："服务端只支持主动模式，故由 App 侧开 ServerSocket 并把本地 IP/端口经 PORT 上报…否则换车/换网段后 PORT 会指向错误地址导致数据连接超时" | 与测试端结论一致：PORT 地址必须运行时探测，不能写死 |
| 仪表 FTP 无 SITE CHMOD/EXEC | `FtpSrDeployer` 注释与实测（500） | 上传后文件权限为 644，**不可执行**，必须另找 chmod 途径 |
| 仪表存在 RPC shell 通道 | `SrRpcClient`：`RPC_PORT = 30510`，帧结构 `inner + "shell" + cmd`，`exec(host, cmd)` | 可能直接解决 chmod/启动/读日志，免重启 |
| 开机自启已带 chmod 兜底 | `srboot.sh` 第 1 段：`chmod 755 $P/srparse.awk $P/srframe.sh $P/srstream.sh $P/srboot.sh $P/srwatch.sh` | 把 `srbridge` 加入该列表即获得执行权限，但需下次开机生效 |
| 仪表有 nc | `srstream.sh` 用 nc 主动连车机 7000 推流 | 仪表可作为 nc 客户端从车机拉取文件 |

## 2. 三条通道（按推荐顺序）

### A. RPC 30510 拉取 + 现场改权限（最快，一条通道全解决）

```sh
# 车机侧先挂一个一次性发送端（车机 nc -l 支持，测试端已确认 Toybox 0.8.4）
nc -l -p 7100 < /data/local/tmp/srbridge.armv7 &

# 仪表侧（经 RPC 30510 执行，一条命令串起 拉取→校验→改名→授权→试跑）
nc 172.20.1.45 7100 > /data/p7assist/probe/srbridge.bin
mv /data/p7assist/probe/srbridge.bin /data/p7assist/probe/srbridge   # 严禁 *.new 命名
chmod 755 /data/p7assist/probe/srbridge
ls -l /data/p7assist/probe/srbridge
```

优点：不依赖 FTP 传二进制、不依赖重启仪表、可顺带完成 chmod 与首次试跑（`./srbridge -h`、`-stdout -interval 200ms`）。
前置待验证：RPC 30510 是否放行 `nc`/`chmod` 这类命令（有无白名单、单条命令长度上限、是否只允许白名单脚本）。
建议测试端先用一条无害命令试水：`chmod 644 /data/p7assist/probe/.wtest && ls -l /data/p7assist/probe/.wtest`。

### B. FTP(TYPE I) 上传 + RPC 仅做 chmod（RPC 若限流时的折中）

车机侧 FTP 客户端为主动模式，PORT 参数化按测试端给的写法（`ip route get` 取 src，校验同网段，
`tr '.' ','`）。上传两段式改名：`STOR srbridge.bin` → `RNFR/RNTO srbridge`，**中间名不得为 `*.new`**。
上传后 SIZE/MD5 回读校验，再用 A 的 `chmod 755` 一步补齐权限。

### C. 全离线：FTP 上传 + 改 srboot.sh + 重启仪表（兜底，已验证路径）

FTP 上传（同上）→ 在 `srboot.sh` 的 chmod 列表中加入 `$P/srbridge` → 重启仪表一次由 `p7boot.sh` 拉起。
代价是一次整机重启，且灰度期每次换版本都要重启，不适合阶段 A~D 的反复迭代，仅作 A/B 都不通时的兜底。

## 3. 与测试端三点确认的对应关系

1. handler_p2.sh：每连接独立、EOF 即退、不做长连接复用 —— 与 `nc -L` 派生语义一致；
   `PER_CONN=100` 保持在**推送端**，接收端不设第二重上限（避免两端各设上限造成边界丢帧、且断连判据二义）。
2. 最小验证二进制：`miniprobe/miniprobe.go` 已交付，由开发端用 Go 1.20.14 编译；
   通过标准 = 四项（futex/epoll/monotonic/fileio）全 PASS、退出码 0。
3. srbridge 二进制落位责任人：**测试端**执行（只有车机在 172.20.1.40 网段内，开发端无车载内网通路）；
   建议走通道 A，开发端提供命令串与校验值，测试端执行并回传 `ls -l` 与首次运行输出。

## 4. PORT 参数化代码归属

`PORT a,b,c,d,p1,p2` 由**发起 FTP 会话的一方**上报自身地址，因此参数化代码写在**车机侧**脚本（或 App 内的 FtpChannel 调用点），
仪表侧不参与。仪表侧是 FTP 服务端，只接受连接，其地址 `172.20.1.40` 是常量。
*（内容由AI生成，仅供参考）*


---

## 六、handler_p2.sh v2 修复记录（对应测试端四点）

| 缺陷 | v1 行为 | v2 做法 |
|---|---|---|
| lines_total 算错 | 统计的是帧数而非行数（3 帧报 3） | 分列为 `frames`（帧数）与 `lines_total`（实际写入行数，每帧 +34），实测 102 正确 |
| 半帧判据 | 只判 `lines < 34` | 改为 `lines != 34`，35 行异常帧同样按 bad 丢弃；帧边界只由 `^T=` 决定，丢弃一帧不连锁污染后续帧 |
| 并发无锁 | 多连接派生多个 awk 同写一个文件 | 结构性隔离：每连接写独立段文件 `$OUTBASE.<ts>.<pid>.part`，收尾 `mv` 为 `.seg`，空连接 `rm` 并记 `conn_empty`。Toybox 无 flock，同 uid 下 `.part` 按 pid 命名天然不冲突 |
| rotate 太短 | 整文件清空、保留 600 帧（≈30s） | 改为按段滚动：保留最近 `SEGKEEP=12` 段（默认 100 帧/段 ≈ 1200 帧、约 60~70s 窗口），按 mtime 丢最旧段，不做整文件清空 |

读取侧约定：`.part` 是进行中文件、`.seg` 是已收尾文件，读取方只认 `.seg` 即可得到完整帧，不会读到半帧。

`PER_CONN` 上限只留在推送端（srstream 的 `-n 100`），接收端不再设连接数上限。

## 七、灰度 baseline 采集口径

`srlive.txt` 不能作基准：它是 11-20 的 9.6MB 调试残留（`@@@FRAME` + Python dict，`grep -c "T=" = 0`），且 `srframe.sh` 里没有写该文件的语句。建议 `mv` 归档留证，不要删除，避免日后拿错文件。

采基准用 `baseline_collect.sh`（同目录），要点：

1. 必须 `setsid` 后台跑，30510 RPC 读超时 20s，前台长任务会被截断。
2. 第一步清场：先杀 `srwatch.sh` 再杀 `srstream.sh`（srwatch 每 30s 会把 srstream 拉回来）。故障树提醒：采集期间不要重启仪表，`p7boot.sh` 会把 srwatch 拉回来抢 7000。
3. 内容基准：3 组 × 100 帧，逐组记 `md5 / lines / frames / elapsed`，任一帧内容不一致即本次灰度判失败。
4. 性能基准：另采旧链路 20 帧均值（当前量级 378~715ms/帧）。
5. 采集结果回传 md5 与耗时后，再定灰度验收阈值（建议：内容 md5 全等 + 单帧中位耗时 ≤ 旧链路中位耗时）。
*（内容由AI生成，仅供参考）*

## 八、srbridge 常驻进程（阶段 B）

### 8.1 交付物与校验（dist/）
| 文件 | 大小 | sha256 |
|---|---|---|
| srbridge | 2097152 | e20e7287f3491096d6bce9ac9073e409f07fbe2d258d3def3f5168c4cef8aa9b |
| miniprobe | 1966080 | 9c99e01930dd49dbf682b11447775e7e3e9f75cde050c38746c89872732b1241 |

编译口径：Go 1.20.14，`GOOS=linux GOARCH=arm GOARM=7 CGO_ENABLED=0`，`-trimpath -ldflags "-s -w"`。ELF 头校验：32 位、小端、ET_EXEC、EM_ARM(40)，无动态解释器依赖。

### 8.2 设计要点（与 srstream.sh 的差异）
| 项 | srstream.sh + nc | srbridge |
|---|---|---|
| 每帧开销 | 每帧 fork 一次 sh + 一次 TCP 建连 | 常驻进程 + 常驻采集管道 + 长连接复用 |
| 帧切分 | 依赖 awk 输出整段 | 行缓冲，满 34 行即发，帧边界只由 `^T=` 判定 |
| 背压 | 无（管道阻塞） | 队列满丢最旧帧，保实时（drop 计数） |
| 断线 | 无重连，靠 srwatch 每 30s 拉回 | 内建重连 + 退避，写超时 3s |
| 单实例 | 无（历史出现过 2 个 srstream 实例） | `flock .srbridge.lock`，第二实例退出码 2 |
| 日志 | 无 | `-log` 文件 + 512KB 单代滚动 |
| 段无限增长 | 不涉及（每连接 EOF 收尾） | `-recycle 100` 每 100 帧主动断开重连，让接收端 .part 正常收尾成 .seg |

### 8.3 关键语义（需测试端确认口径）
1. **34 行满即发**：不等下一帧首行，延迟最低；接收端总能看到 34 行合法帧。
2. **35 行异常帧**：发该帧前 34 行，多出的尾行作为孤儿行丢弃并计入 `over`。接收端不会感知到行数异常，只会少一个尾部字段。
3. **20 行残帧**：整帧丢弃，计入 `short`。
4. **帧首非 `T=`**：整帧前导丢弃并计入 `short`/`over`，不会污染下一帧边界。

### 8.4 部署（通道 A，一条命令）
在车机 root shell（30510）执行：
```sh
nc -l -p 7100 > /data/p7assist/probe/srbridge.bin &
nc 172.20.1.45 7100 > /data/p7assist/probe/srbridge.fromdev
mv /data/p7assist/probe/srbridge.fromdev /data/p7assist/probe/srbridge
chmod 755 /data/p7assist/probe/srbridge
ls -l /data/p7assist/probe/srbridge
```
> 实际中转由开发端在 7100 上投递文件，测试端只需保证上面前两条在同一时间窗内闭合。禁止使用 `*.new` 命名（App 内 FTP 部署器会把该后缀当临时文件清理）。

### 8.5 运行与观测
```sh
# 冒烟：只发一帧，不发 socket，校验采集管道是否通
/data/p7assist/probe/srbridge -stdout -once -v -cmd "/data/p7assist/probe/srframe.sh -n 1"

# 正式：常驻推送到车机 7001
setsid /data/p7assist/probe/srbridge \
  -addr 172.20.1.40:7001 -log /data/p7assist/probe/srbridge.log \
  >/dev/null 2>&1 &

# 观测
tail -n 20 /data/p7assist/probe/srbridge.log
ls -l /data/local/tmp/sr_live_p2.txt.*.seg
```
stats 字段含义：`frames`采集完整帧数、`sent`成功写 socket 帧数、`short`残帧丢弃、`over`超限孤儿行、`drop`队列背压丢弃、`werr`写失败、`recon`重连次数、`crestart`采集命令重启次数。

### 8.6 验收标准
1. `-stdout -once` 输出恰好 34 行，首行 `T=`，退出码 0。
2. 常驻 10 分钟后：`werr=0`、`recon ≤ 2`、`crestart=0`、`drop=0`。
3. 接收端 `.seg` 段按 `recycle=100` 稳定滚动，单段 34×100=3400 行、约 70KB。
4. 与旧链路进同一组对照：内容 md5 与 baseline 逐字节一致，单帧中位耗时 ≤ 旧链路中位（旧链路 378~715ms/帧）。

### 8.7 本机自测结论（Windows 同源逻辑，非车机）
用静态假帧集跑同一份帧切分代码，结果：
| 用例 | 输入 | 输出 | 统计 |
|---|---|---|---|
| A | 3 帧 × 34 行 | 每轮 3 帧 = 102 行，T=11/12/13 | frames=n, sent=n, short=0, over=0 |
| B | 34 + 35 + 20 + 34 + 34 + 34 | 发出 T=21/22/24/25/26，35 行帧被截为 34 行、20 行残帧整帧丢弃 | short=1, over=1（每轮） |

### 8.8 仍需车机确认
1. Toybox `sh` 是否在 3.0.35 内核下支持 `-c` 长驻循环（collect 默认 `-shell sh -c`）。
2. `srframe.sh -n` 的单位（帧 or 次），决定 `-cmd` 是否需改为一帧一调用。
3. `-recycle 100` 是否会让车机侧 handler 段切得过碎（当前设定 12 段 × 100 帧 ≈ 1200 帧窗口）。
4. 车机 7001 是否有其他监听占用（灰度前 `netstat -lnp | grep 7001`）。
*（内容由AI生成，仅供参考）*
