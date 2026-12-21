# srparse.awk —— 把 gdbus GetAll 的单行 dict 解析成 24 行帧
#
# 输入：一行形如 {'host-vcu-current-gearlev': <2>, 'host-vehicle-1-sd-info': <[(2, 1, 0, 41.9, 0.3)]>, ...}
# 输出：T / G / S / SP / V7..V11 / LS / LL / LP / LO / C1..C5 / S1..S6，共 24 行
#
# 关键：整行 while 逐段切 <(...)>，不能只 index 一次（否则整行只解出 1 个属性）。
# 属性名在 GetAll 输出里带连字符，统一 norm() 成纯小写+下划线后再查表。

function norm(s) {
  gsub(/[^a-z0-9_]/, "", s)
  return s
}

# 标量取值：D-Bus variant 的第 3 个元素是真实值；取不到统一返回 "0"
function g(k,   v) {
  v = KEY[norm(k)]
  return (v == "") ? "0" : v
}

# 数组取值：RAW 里形如 [(a, b, c)] 或裸 a,b,c；取第 idx 个元素
function arr(k, idx,   s, p, q, n, a) {
  s = RAW[norm(k)]
  if (s == "") return "0"
  p = index(s, "[")
  if (p > 0) {
    q = index(s, "]")
    if (q == 0) q = length(s) + 1
    s = substr(s, p + 1, q - p - 1)
  }
  gsub(/[ \t]/, "", s)
  n = split(s, a, ",")
  return (idx <= n && a[idx] != "") ? a[idx] : "0"
}

# 目标槽位：sd_info = [type, valid, ?, 纵向m, 横向m]；无效输出哨兵
function vslot(n,   tp, x, y, key) {
  key = "host_vehicle_" n "_sd_info"
  tp = arr(key, 1) + 0
  x  = arr(key, 4) + 0
  y  = arr(key, 5) + 0
  if (tp == 0 || x == 0) return "0,0,-60,-8.0,-128"
  return tp ",0," x "," y ",0"
}

# 原始三联（调试旁路 S1..S6）
function triple(n,   key) {
  key = "host_vehicle_" n "_sd_info"
  return arr(key, 1) "," arr(key, 4) "," arr(key, 5)
}

{ line = $0 }

{
  while ((i = index(line, "<(")) > 0) {
    key = substr(line, 1, i - 1)
    rest = substr(line, i + 2)
    j = index(rest, ")>")
    if (j == 0) {
      j = index(rest, ")")
      if (j == 0) break
      vv = substr(rest, 1, j - 1)
      line = substr(rest, j + 1)
    } else {
      vv = substr(rest, 1, j - 1)
      line = substr(rest, j + 2)
    }
    key = norm(key)
    if (key == "") continue
    RAW[key] = vv
    n = split(vv, a, ",")
    if (n >= 3) KEY[key] = a[3]
  }
}

BEGIN {
  T = "0"
  while ((getline ln < "/proc/uptime") > 0) {
    split(ln, up, " ")
    T = up[1]
    break
  }
  close("/proc/uptime")
}

END {
  # 管道模式：gdbus 没给出内容（或全不匹配）时，不要输出一帧全 0 ——
  # 那会被前端当成"没有目标/车道线"的有效帧。直接失败退出，保持上一帧。
  if (length(RAW) == 0) exit 1
  print "T=" T
  print "G=" g("host_vcu_current_gearlev")
  print "S=" g("host_vcu_raw_car_speed")
  print "SP=" g("host_espeed_limit")
  print "V7="  vslot(1)
  print "V8="  vslot(2)
  print "V9="  vslot(3)
  print "V10=" vslot(4)
  print "V11=" vslot(5)
  print "LS=" g("host_elane_status_l") "," g("host_elane_status_r") "," g("host_elane_status_ll") "," g("host_elane_status_rr")
  print "LL=" g("host_elane_line_l") "," g("host_elane_line_r") "," g("host_elane_line_ll") "," g("host_elane_line_rr")
  print "LP=" g("host_elane_param_l") "," g("host_elane_param_r") "," g("host_elane_param_ll") "," g("host_elane_param_rr")
  print "LO=" g("host_elane_order_param_1") "," g("host_elane_order_param_2") "," g("host_elane_order_param_3")
  print "C1=" arr("host_lane_cone_1_info", 1)
  print "C2=" arr("host_lane_cone_2_info", 1)
  print "C3=" arr("host_lane_cone_3_info", 1)
  print "C4=" arr("host_lane_cone_4_info", 1)
  print "C5=" arr("host_lane_cone_5_info", 1)
  print "S1=" triple(1)
  print "S2=" triple(2)
  print "S3=" triple(3)
  print "S4=" triple(4)
  print "S5=" triple(5)
  print "S6=" triple(6)
}
