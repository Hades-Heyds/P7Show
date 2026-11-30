# p7 SR 精简帧解析器
# 输入：gdbus call ... Properties.GetAll 的原始输出（单行 dict）
# 输出：key=value 行式精简帧
# v2 2026-11-21: 整行内循环提取全部属性
# v3 2026-11-21: V 段数据源由 host_eforward_vehicle_*（实测为死信号，恒为哨兵）
#                切换为 host_vehicle_N_sd_info【type,valid,?,纵向m,横向m】；修正锥桶嵌套数组解析
# v4 2026-11-22: 追加 R 段（超声波雷达）、RS 段（雷达格距）、RK 段（雷达显示状态）、
#                MR 段（毫米波状态）、PF 段（泊车位）、WD 段（预警指示）、ST 段（车道线起点）、
#                CV 段（曲率近似 2*C2）、AG 段（各信号组最新时间戳年龄 ms，用于自动判死活）
#                原 v3 全部行保持不变，向后兼容

{
  line = $0;
  while ((i = index(line, "<(")) > 0) {
    key = substr(line, 1, i - 1);
    gsub(/[^a-z0-9_]/, "", key);
    v = substr(line, i + 2);
    p = index(v, ")");
    if (p == 0) break;
    vv = substr(v, 1, p - 1);
    line = substr(v, p + 1);
    if (key == "") continue;
    RAW[key] = vv;
    n = split(vv, a, ",");
    if (n < 3) continue;
    val = a[3];
    gsub(/^[ \t]+/, "", val);
    gsub(/[ \t]+$/, "", val);
    KEY[key] = val;
    # 时间戳：取 int64 之后的数字串（数组值时 a[4] 会错位，必须按 token 定位）
    q = index(vv, "int64");
    if (q > 0) {
      tv = substr(vv, q + 5);
      gsub(/[^0-9]/, "", tv);
      if (tv != "") TS[key] = tv + 0;
    }
  }
}

function g(k,   d) {
  d = KEY[k];
  if (d == "") d = "0";
  return d;
}

# 取 vv 中方括号内第 idx 个元素
function sq(k, idx,   s, arr, m) {
  s = RAW[k];
  if (s == "") return "";
  m = index(s, "[");
  if (m == 0) return "";
  s = substr(s, m + 1);
  m = index(s, "]");
  if (m > 0) s = substr(s, 1, m - 1);
  gsub(/ /, "", s);
  split(s, arr, ",");
  return arr[idx];
}

# 车辆目标槽位：App 侧 V 行 = type,color,x,y,angle
function vslot(n,   k, t, vd, x, y) {
  k = "host_vehicle_" n "_sd_info";
  if (RAW[k] == "") return "0,0,-60,-8.0,-128";
  t = sq(k, 1) + 0;
  vd = sq(k, 2) + 0;
  x = sq(k, 4) + 0;
  y = sq(k, 5) + 0;
  if (t == 0 || vd == 0 || x == 0) return "0,0,-60,-8.0,-128";
  return t ",0," x "," y ",0";
}

function cval(n,   k) {
  k = "host_lane_cone_" n "_info";
  return sq(k, 1) + 0;
}

# 某前缀（或第二前缀）下所有属性中最新的时间戳距帧内最新时间戳的毫秒差
# 返回 -1 表示该组无任何时间戳；数值越小越新鲜，越大越可能是死信号
function maxage(p1, p2,   k, best, t, l1) {
  best = 0;
  l1 = length(p1);
  for (k in TS) {
    t = 0;
    if (substr(k, 1, l1) == p1) t = 1;
    else if (p2 != "" && substr(k, 1, length(p2)) == p2) t = 1;
    if (t && TS[k] > best) best = TS[k];
  }
  if (best == 0 || MAXTS == 0) return -1;
  return int((MAXTS - best) / 1000);
}

END {
  up = "0";
  getline ln < "/proc/uptime";
  split(ln, tp, " ");
  if (tp[1] != "") up = tp[1];

  MAXTS = 0;
  for (k in TS) if (TS[k] > MAXTS) MAXTS = TS[k];

  print "T=" up;
  print "G=" g("host_vcu_current_gearlev");
  print "S=" g("host_vcu_raw_car_speed");
  print "SP=" g("host_espeed_limit");
  print "V7=" vslot(1);
  print "V8=" vslot(2);
  print "V9=" vslot(3);
  print "V10=" vslot(4);
  print "V11=" vslot(5);
  print "LS=" g("host_elane_status_l") "," g("host_elane_status_r") "," g("host_elane_status_ll") "," g("host_elane_status_rr");
  print "LL=" g("host_elane_line_l") "," g("host_elane_line_r") "," g("host_elane_line_ll") "," g("host_elane_line_rr");
  print "LP=" g("host_elane_param_l") "," g("host_elane_param_r") "," g("host_elane_param_ll") "," g("host_elane_param_rr");
  print "LO=" g("host_elane_order_param_1") "," g("host_elane_order_param_2") "," g("host_elane_order_param_3");
  print "C1=" cval(1);
  print "C2=" cval(2);
  print "C3=" cval(3);
  print "C4=" cval(4);
  print "C5=" cval(5);
  print "S1=" sq("host_vehicle_1_sd_info", 1) "," sq("host_vehicle_1_sd_info", 4) "," sq("host_vehicle_1_sd_info", 5);
  print "S2=" sq("host_vehicle_2_sd_info", 1) "," sq("host_vehicle_2_sd_info", 4) "," sq("host_vehicle_2_sd_info", 5);
  print "S3=" sq("host_vehicle_3_sd_info", 1) "," sq("host_vehicle_3_sd_info", 4) "," sq("host_vehicle_3_sd_info", 5);
  print "S4=" sq("host_vehicle_4_sd_info", 1) "," sq("host_vehicle_4_sd_info", 4) "," sq("host_vehicle_4_sd_info", 5);
  print "S5=" sq("host_vehicle_5_sd_info", 1) "," sq("host_vehicle_5_sd_info", 4) "," sq("host_vehicle_5_sd_info", 5);
  print "S6=" sq("host_vehicle_6_sd_info", 1) "," sq("host_vehicle_6_sd_info", 4) "," sq("host_vehicle_6_sd_info", 5);

  # ---- v4 新增：雷达 / 泊车 / 预警 / 车道起点 / 曲率 / 时效 ----
  # 前后雷达提示距离（原厂写距离文字的输入，单位未证实）
  print "RD=" g("host_eradar_fdistance") "," g("host_eradar_rdistance");
  # 超声波雷达 12 路等级：fl,fr,rl,rr,fcl,fcr,rcl,rcr,fsl,fsr,rsl,rsr；0=无障碍，255=无数据
  print "RL=" g("host_eradar_level_fl") "," g("host_eradar_level_fr") "," g("host_eradar_level_rl") "," g("host_eradar_level_rr") "," g("host_eradar_level_fcl") "," g("host_eradar_level_fcr") "," g("host_eradar_level_rcl") "," g("host_eradar_level_rcr") "," g("host_eradar_level_fsl") "," g("host_eradar_level_fsr") "," g("host_eradar_level_rsl") "," g("host_eradar_level_rsr");
  # 超声波雷达 12 路格距原始值：同序 fl,fr,rl,rr,fcl,fcr,rcl,rcr,fsl,fsr,rsl,rsr；255=无数据
  print "RS=" g("host_eradar_spacing_fol") "," g("host_eradar_spacing_for") "," g("host_eradar_spacing_rol") "," g("host_eradar_spacing_ror") "," g("host_eradar_spacing_fcl") "," g("host_eradar_spacing_fcr") "," g("host_eradar_spacing_rcl") "," g("host_eradar_spacing_rcr") "," g("host_eradar_fsl") "," g("host_eradar_fsr") "," g("host_eradar_rsl") "," g("host_eradar_rsr");
  print "RK=" g("host_eradar_display_state");
  # 毫米波雷达状态：总状态,fc,fl,fr,rcl,rcr
  print "MR=" g("host_emwradar_status") "," g("host_emwradar_status_fc") "," g("host_emwradar_status_fl") "," g("host_emwradar_status_fr") "," g("host_emwradar_status_rcl") "," g("host_emwradar_status_rcr");
  # 泊车位：区域,左1,左2,左3,右1,右2,右3
  print "PF=" g("host_eparking_area") "," g("host_eparking_l1") "," g("host_eparking_l2") "," g("host_eparking_l3") "," g("host_eparking_r1") "," g("host_eparking_r2") "," g("host_eparking_r3");
  # 预警/提示指示：交通标志,FCW_AEB,eind关闭状态,MRR前碰警告,AVP灯
  print "WD=" g("host_eind_trs_warn") "," g("host_eind_fcw_aeb") "," g("host_fcw_aeb_close_status") "," g("host_scu_mrr_fcw_warning_st") "," g("host_park_avp_light_st");
  # 车道线可绘起点：l,r,ll,rr（配合 LL 的 range 裁切）
  print "ST=" g("host_estart_lane_line_l") "," g("host_estart_lane_line_r") "," g("host_estart_lane_line_ll") "," g("host_estart_lane_line_rr");
  # 曲率近似：k ~= 2*C2（三次多项式 y=c0+c1*s+c2*s^2+c3*s^3，小角度下 2*c2 即曲率 1/m）
  print "CV=" sprintf("%.8f", 2 * (g("host_elane_order_param_2") + 0));
  # 各信号组最新字段年龄（ms）：R=雷达 P=泊车 L=车道线 V=周车 E=eforward旧源；-1=无数据
  print "AG=R:" maxage("host_eradar_", "host_emwradar_") ",P:" maxage("host_eparking_", "") ",L:" maxage("host_elane_", "") ",V:" maxage("host_vehicle_", "") ",E:" maxage("host_eforward_vehicle_", "");
}
