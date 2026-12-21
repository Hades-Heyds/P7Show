# srmon.awk —— 事件驱动版 SR 帧生成器（常驻，不每帧 fork gdbus）
#
# 输入（同一个 awk 进程按顺序读）：
#   1) 第一行：`gdbus call ... GetAll` 的完整 dict，用来建 317 属性的初值
#   2) 之后每行：`gdbus monitor` 打出来的 PropertiesChanged 信号
# 输出：每检测到"关键属性"发生变化，立即输出一帧 24 行 key=value（格式与 srparse.awk 一致）
#
# 相对 srparse.awk 的两点改进：
#   - 标量属性（如 host-vcu-raw-car-speed 的 <65.0>）也能取值。srparse.awk 只认
#     `<(...)` 形式，标量取不到，所以 S（车速）一直是 0。
#   - 增量更新：只在变化时组帧，不再每帧重拉 21 KB / 317 属性。

# 属性名归一化：D-Bus 里可能写成 host-elane-status-l，也可能写 host_elane_status_l，
# 统一成下划线形式，避免"连字符被删光、查不到"这类对不上的问题。
function norm(s) {
  gsub(/[^a-z0-9]+/, "_", s)
  gsub(/^_+/, "", s)
  gsub(/_+$/, "", s)
  return s
}

# 标量取值
function g(k,   v) { v = KEY[norm(k)]; return (v == "") ? "0" : v }

# 数组取值：RAW 里可能是 "(a, b, c)" 也可能是 "[(a, b, c)]"
function arr(k, idx,   s,p,q,n,a) {
  s = RAW[norm(k)]
  if (s == "") return "0"
  p = index(s, "[")
  if (p > 0) {
    q = index(s, "]")
    if (q == 0) q = length(s) + 1
    s = substr(s, p + 1, q - p - 1)
  }
  gsub(/^\(/, "", s); gsub(/\)$/, "", s)
  gsub(/[ \t]/, "", s)
  n = split(s, a, ",")
  return (idx <= n && a[idx] != "") ? a[idx] : "0"
}

function vslot(n,   tp, x, y, key) {
  key = "host_vehicle_" n "_sd_info"
  tp = arr(key, 1) + 0
  x  = arr(key, 4) + 0
  y  = arr(key, 5) + 0
  if (tp == 0 || x == 0) return "0,0,-60,-8.0,-128"
  return tp ",0," x "," y ",0"
}

function triple(n,   key) {
  key = "host_vehicle_" n "_sd_info"
  return arr(key, 1) "," arr(key, 4) "," arr(key, 5)
}

# 这几类属性变了才值得组一帧；其余（车门、灯光、空调…）忽略，避免多余帧
function is_key(k) {
  if (k == "host_vcu_raw_car_speed") return 1
  if (k == "host_espeed_limit") return 1
  if (k ~ /^host_elane_(status|line|param)_(l|r|ll|rr)$/) return 1
  if (k ~ /^host_elane_order_param_[123]$/) return 1
  if (k ~ /^host_vehicle_[1-6]_sd_info$/) return 1
  if (k ~ /^host_lane_cone_[1-5]_info$/) return 1
  return 0
}

# 写 KEY：标量直接用，元组沿用"取第 3 个元素"的老约定
function dset(k, v,   n,a) {
  n = split(v, a, ",")
  if (index(v, "(") == 0) { KEY[k] = v; return }
  if (n >= 3) KEY[k] = a[3]
}

# 解析一行里的 {'key': <value>, ...}
# chk=1 时，遇到关键属性就置 dirty
function parse_dict(s, chk,   i,j,k,v) {
  i = index(s, "{"); if (i == 0) return 0
  s = substr(s, i + 1)
  while ((i = index(s, "'")) > 0) {
    s = substr(s, i + 1)
    j = index(s, "'"); if (j == 0) break
    k = substr(s, 1, j - 1)
    s = substr(s, j + 1)
    i = index(s, ": <"); if (i == 0) break
    s = substr(s, i + 3)
    j = index(s, ">"); if (j == 0) break
    v = substr(s, 1, j - 1)
    s = substr(s, j + 1)
    if (k != "") {
      k = norm(k)
      RAW[k] = v
      dset(k, v)
      if (chk && is_key(k)) dirty = 1
    }
  }
  return 1
}

function uptime(   ln,up) {
  while ((getline ln < "/proc/uptime") > 0) { split(ln, up, " "); close("/proc/uptime"); return up[1] }
  close("/proc/uptime")
  return "0"
}

# 输出一律走 stderr：awk 往管道写 stdout 是 4 KB 块缓冲，一帧 700 B 要攒 6 帧
# 才会吐一次，SR 会变成"一次蹦 6 帧"的一顿一顿。stderr 在 stdio 里无缓冲，
# 逐行立刻可见。srmon.sh 里用 `2>&1 1>/dev/null` 把它接到 nc。
function o(s) { print s > "/dev/stderr" }

function emit(   T) {
  if (length(RAW) == 0) return 0
  T = uptime()
  o("T=" T)
  o("G="  g("host_vcu_current_gearlev"))
  o("S="  g("host_vcu_raw_car_speed"))
  o("SP=" g("host_espeed_limit"))
  o("V7="  vslot(1))
  o("V8="  vslot(2))
  o("V9="  vslot(3))
  o("V10=" vslot(4))
  o("V11=" vslot(5))
  o("LS=" g("host_elane_status_l") "," g("host_elane_status_r") "," g("host_elane_status_ll") "," g("host_elane_status_rr"))
  o("LL=" g("host_elane_line_l") "," g("host_elane_line_r") "," g("host_elane_line_ll") "," g("host_elane_line_rr"))
  o("LP=" g("host_elane_param_l") "," g("host_elane_param_r") "," g("host_elane_param_ll") "," g("host_elane_param_rr"))
  o("LO=" g("host_elane_order_param_1") "," g("host_elane_order_param_2") "," g("host_elane_order_param_3"))
  o("C1=" arr("host_lane_cone_1_info", 1))
  o("C2=" arr("host_lane_cone_2_info", 1))
  o("C3=" arr("host_lane_cone_3_info", 1))
  o("C4=" arr("host_lane_cone_4_info", 1))
  o("C5=" arr("host_lane_cone_5_info", 1))
  o("S1=" triple(1))
  o("S2=" triple(2))
  o("S3=" triple(3))
  o("S4=" triple(4))
  o("S5=" triple(5))
  o("S6=" triple(6))
  nframes++
  return 1
}

BEGIN { dirty = 0; nframes = 0; primed = 0 }

{
  if (index($0, "PropertiesChanged") > 0) {
    dirty = 0
    parse_dict($0, 1)
    if (dirty) emit()
    next
  }
  # 非信号行：GetAll 的完整 dict（只在第一行出现），建初值但不出帧
  if (!primed && index($0, "{") > 0) {
    parse_dict($0, 0)
    if (length(RAW) > 0) { primed = 1; emit() }
  }
}
