/*!
 * wx-source.js — SRViewer v1.10.115 天气取数链路（可搬运单文件版）
 *
 * 抽出范围（纯数据层，无渲染依赖）：
 *   1. 四级定位回退：车机 GPS（SRNative.getLocation）→ IP 定位（ipwho.is）→ localStorage 缓存 → 默认坐标
 *   2. open-meteo 天气取数（weather_code / is_day / sunrise / sunset）
 *   3. WMO 天气码归一化（rain / snow / fog / clear）
 *   4. NOAA 简化太阳位置解算（高度角 alt / 方位角 az）
 *   5. 刷新调度：30 分钟 TTL、5 分钟巡检、250ms 车头朝向轮询、防重入、请求序号防脏写
 *
 * 未抽出（属于渲染层，由调用方自行实现）：
 *   three.js 天空渐变纹理 / key 光与阴影 / 银河光 / 雨雪粒子 / DOM 状态文字
 *
 * 依赖：无（浏览器 / 车机 WebView / Node 均可）
 * 许可：随原包
 */
(function (global, factory) {
  if (typeof module === 'object' && typeof module.exports === 'object') {
    module.exports = factory(global);
  } else {
    global.WxSource = factory(global);
  }
})(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function (global) {
  'use strict';

  var VERSION = '1.0.0';

  /* ============================================================
   * 默认配置
   * ============================================================ */
  var DEFAULTS = {
    // 兜底坐标（原包硬编码广州）
    lat: 23.13,
    lon: 113.26,
    city: '广州',

    cacheKey: 'wxcache',          // localStorage key
    storage: null,                // {get(k), set(k,v)}，缺省用 localStorage（无则内存）

    httpTimeout: 8000,            // open-meteo 超时
    ipTimeout: 6000,              // ipwho.is 超时

    weatherTtl: 30 * 60 * 1000,   // 天气有效期 30 分钟
    locTtl: 6 * 3600 * 1000,      // 定位超过 6 小时才允许走 IP 回退
    tickEvery: 5 * 60 * 1000,     // 巡检周期 5 分钟
    headingPollMs: 250,           // 车头朝向轮询周期（原包注释写 800ms，实际 250ms）
    moveEpsilon: 0.0005,          // 判定"位置已移动"的经纬度阈值（≈55m）

    native: null,                 // {getLocation(), refreshLocation?(), grantLocation?()}，缺省探测 global.SRNative
    useIpFallback: true,

    // 雾码 45/48 的归类：'clear' 与原包一致；'fog' 则单独归为雾（推荐）
    fogAs: 'clear',

    urlWeather: 'https://api.open-meteo.com/v1/forecast',
    urlIp: 'https://ipwho.is/'
  };

  /* ============================================================
   * 工具
   * ============================================================ */
  function isNum(v) {
    return typeof v === 'number' && isFinite(v);
  }

  function extend(target, src) {
    for (var k in src) {
      if (Object.prototype.hasOwnProperty.call(src, k)) target[k] = src[k];
    }
    return target;
  }

  /** 带超时 + 可中断 + 禁用缓存的 JSON GET */
  function fetchJson(url, ms) {
    return new Promise(function (resolve, reject) {
      var ctl = (typeof AbortController !== 'undefined') ? new AbortController() : null;
      var done = false;
      var timer = setTimeout(function () {
        if (done) return;
        done = true;
        if (ctl) { try { ctl.abort(); } catch (e) {} }
        reject(new Error('timeout ' + (ms || 8000) + 'ms'));
      }, ms || 8000);

      fetch(url, { signal: ctl ? ctl.signal : undefined, cache: 'no-store' })
        .then(function (r) {
          if (!r.ok) throw new Error('http ' + r.status);
          return r.json();
        })
        .then(function (j) {
          if (done) return;
          done = true;
          clearTimeout(timer);
          resolve(j);
        })
        .catch(function (e) {
          if (done) return;
          done = true;
          clearTimeout(timer);
          reject(e);
        });
    });
  }

  /* ============================================================
   * 天气码归一化
   *   rain : 51–67（毛毛雨/雨/冻雨）、80–82（阵雨）、>=95（雷暴，原包归为雨）
   *   snow : 71–77（雪）、85–86（阵雪）
   *   fog  : 45 / 48（仅当 fogAs==='fog'）
   *   clear: 其余
   * ============================================================ */
  function kindOf(code, fogAs) {
    code = +code || 0;
    if ((code >= 51 && code <= 67) || (code >= 80 && code <= 82) || code >= 95) return 'rain';
    if ((code >= 71 && code <= 77) || (code >= 85 && code <= 86)) return 'snow';
    if ((code === 45 || code === 48) && fogAs === 'fog') return 'fog';
    return 'clear';
  }

  function kindText(kind) {
    return { rain: '下雨', snow: '下雪', fog: '有雾', clear: '晴' }[kind] || '晴';
  }

  function isPrecip(kind) {
    return kind === 'rain' || kind === 'snow';
  }

  /* ============================================================
   * NOAA 简化太阳位置（与原包 wxSun 完全等价）
   * 返回 { alt: 高度角(度), az: 方位角(度，正北=0 顺时针) }
   * ============================================================ */
  function sunPosition(date, lat, lon) {
    var rad = Math.PI / 180;
    var start = Date.UTC(date.getFullYear(), 0, 0);
    var dayNo = (Date.UTC(date.getFullYear(), date.getMonth(), date.getDate()) - start) / 86400000;
    var gamma = 2 * Math.PI / 365 * (dayNo - 1 + (date.getHours() + date.getMinutes() / 60 - 12) / 24);

    var eqtime = 229.18 * (0.000075 + 0.001868 * Math.cos(gamma) - 0.032077 * Math.sin(gamma)
                 - 0.014615 * Math.cos(2 * gamma) - 0.040849 * Math.sin(2 * gamma));
    var decl = 0.006918 - 0.399912 * Math.cos(gamma) + 0.070257 * Math.sin(gamma)
             - 0.006758 * Math.cos(2 * gamma) + 0.000907 * Math.sin(2 * gamma)
             - 0.002697 * Math.cos(3 * gamma) + 0.00148 * Math.sin(3 * gamma);

    var tz = -date.getTimezoneOffset() / 60;
    var tst = date.getHours() * 60 + date.getMinutes() + date.getSeconds() / 60 + eqtime + 4 * lon - 60 * tz;
    var ha = (tst / 4 - 180) * rad;
    var phi = lat * rad;

    var alt = Math.asin(Math.sin(phi) * Math.sin(decl) + Math.cos(phi) * Math.cos(decl) * Math.cos(ha)) / rad;
    var az = Math.atan2(Math.sin(ha), Math.cos(ha) * Math.sin(phi) - Math.tan(decl) * Math.cos(phi)) / rad + 180;
    az = (az + 360) % 360;

    return { alt: alt, az: az };
  }

  /* ============================================================
   * 车机原生定位 JSON 解析（SRNative.getLocation 的返回契约）
   *   { ok, lat, lon, acc, provider, heading, perm, adb, ageMs, state }
   * ============================================================ */
  function parseNative(raw) {
    var g = raw;
    if (typeof raw === 'string') {
      try { g = JSON.parse(raw); } catch (e) { return null; }
    }
    if (!g || typeof g !== 'object') return null;

    return {
      ok: g.ok === 1 && isNum(g.lat) && isNum(g.lon),
      lat: isNum(g.lat) ? +g.lat : null,
      lon: isNum(g.lon) ? +g.lon : null,
      heading: (isNum(g.heading) && g.heading >= 0) ? +g.heading : null,
      acc: isNum(g.acc) ? +g.acc : null,
      provider: g.provider || null,
      ageMs: isNum(g.ageMs) ? +g.ageMs : null,
      perm: g.perm === 1,
      adb: g.adb === 1,
      state: g.state || null
    };
  }

  /* ============================================================
   * 构造
   * ============================================================ */
  function WxSource(opts) {
    if (!(this instanceof WxSource)) return new WxSource(opts);

    this.o = extend(extend({}, DEFAULTS), opts || {});
    this._handlers = {};
    this._timers = [];
    this._seq = 0;
    this._memStore = {};

    this.state = {
      on: false,
      ready: false,
      inFlight: false,

      lat: this.o.lat,
      lon: this.o.lon,
      city: this.o.city,
      source: '默认',
      sourceKind: 'default',        // native | ip | cache | default
      degraded: true,               // 定位降级标记（原包无此字段，见 README「修复」）

      code: 1,
      kind: 'clear',
      isDay: 1,
      sunrise: '07:00',
      sunset: '17:43',

      alt: 20,
      az: 180,
      heading: 0,
      headingSmooth: 0,
      headingValid: false,

      fetchAt: 0,
      locAt: 0,
      updatedAt: 0,

      moved: false,
      dayMismatch: false,           // is_day 与太阳高度角判定冲突
      lastError: null
    };
  }

  WxSource.VERSION = VERSION;
  WxSource.kindOf = kindOf;
  WxSource.kindText = kindText;
  WxSource.isPrecip = isPrecip;
  WxSource.sunPosition = sunPosition;
  WxSource.parseNative = parseNative;

  var P = WxSource.prototype;

  /* ============================================================
   * 事件
   * ============================================================ */
  P.on = function (ev, fn) {
    (this._handlers[ev] || (this._handlers[ev] = [])).push(fn);
    return this;
  };

  P.off = function (ev, fn) {
    var list = this._handlers[ev];
    if (!list) return this;
    if (!fn) { delete this._handlers[ev]; return this; }
    var i = list.indexOf(fn);
    if (i >= 0) list.splice(i, 1);
    return this;
  };

  P._emit = function (ev, payload) {
    var list = this._handlers[ev];
    if (!list) return;
    for (var i = 0; i < list.length; i++) {
      try { list[i](payload, this); } catch (e) {
        if (typeof console !== 'undefined' && console.error) console.error('[WxSource] handler error', ev, e);
      }
    }
  };

  /* ============================================================
   * 存储抽象
   * ============================================================ */
  P._store = function () {
    var self = this;
    if (this.o.storage) return this.o.storage;
    if (!this._storeAdapter) {
      var ls = null;
      try { ls = global && global.localStorage ? global.localStorage : null; } catch (e) { ls = null; }
      this._storeAdapter = ls ? {
        get: function (k) { try { return ls.getItem(k); } catch (e) { return null; } },
        set: function (k, v) { try { ls.setItem(k, v); } catch (e) {} }
      } : {
        get: function (k) { return Object.prototype.hasOwnProperty.call(self._memStore, k) ? self._memStore[k] : null; },
        set: function (k, v) { self._memStore[k] = v; }
      };
    }
    return this._storeAdapter;
  };

  /* ============================================================
   * 缓存
   * ============================================================ */
  P.saveCache = function () {
    var s = this.state;
    try {
      this._store().set(this.o.cacheKey, JSON.stringify({
        lat: s.lat, lon: s.lon, city: s.city,
        source: s.source, sourceKind: s.sourceKind,
        code: s.code, isDay: s.isDay,
        sunrise: s.sunrise, sunset: s.sunset,
        fetchAt: Date.now()
      }));
    } catch (e) {}
    return this;
  };

  P.loadCache = function () {
    var c = null;
    try { c = JSON.parse(this._store().get(this.o.cacheKey) || 'null'); } catch (e) { c = null; }
    if (!c || !isNum(c.lat) || !isNum(c.lon)) return false;

    var s = this.state;
    s.lat = c.lat;
    s.lon = c.lon;
    s.city = c.city || s.city;
    s.source = c.source || '缓存';
    s.sourceKind = c.sourceKind || 'cache';
    s.degraded = (s.sourceKind !== 'native' && s.sourceKind !== 'ip');
    s.code = (c.code == null ? 1 : +c.code);
    s.kind = kindOf(s.code, this.o.fogAs);
    s.isDay = c.isDay ? 1 : 0;
    s.sunrise = c.sunrise || s.sunrise;
    s.sunset = c.sunset || s.sunset;
    s.fetchAt = c.fetchAt || 0;
    s.ready = true;

    this._recomputeSun();
    this._emit('update', this.getState());
    return true;
  };

  /* ============================================================
   * 原生桥
   * ============================================================ */
  P._native = function () {
    if (this.o.native) return this.o.native;
    if (this._nativeBridge !== undefined) return this._nativeBridge;
    var n = null;
    try {
      n = (global && global.SRNative) ? global.SRNative : null;
    } catch (e) { n = null; }
    this._nativeBridge = n;
    return n;
  };

  P._nativeGet = function () {
    var n = this._native();
    if (!n || typeof n.getLocation !== 'function') return null;
    try { return n.getLocation(); } catch (e) { return null; }
  };

  /** 读取车机 GPS 并写入 state。返回 { ok, moved, reason? } */
  P.readNativeLocation = function () {
    var s = this.state;
    var raw = this._nativeGet();
    if (raw == null) return { ok: false, reason: 'no-bridge' };

    var p = parseNative(raw);
    if (!p) return { ok: false, reason: 'bad-json' };
    if (!p.ok) return { ok: false, reason: 'no-fix', detail: p };

    var eps = this.o.moveEpsilon;
    var moved = Math.abs(p.lat - s.lat) > eps || Math.abs(p.lon - s.lon) > eps;

    s.lat = p.lat;
    s.lon = p.lon;
    s.city = (p.provider === 'gps') ? '车机GPS' : (p.provider || '车机定位');
    s.source = '车机GPS' + (p.acc != null ? ' ±' + Math.round(p.acc) + 'm' : '');
    s.sourceKind = 'native';
    s.degraded = false;
    s.moved = moved;                    // 修复：原包 car/moved 计算后无人消费
    s.locAt = Date.now();

    if (p.heading != null) {
      if (!s.headingValid) s.headingSmooth = p.heading;
      s.heading = p.heading;
      s.headingValid = true;
      s.source += ' · 朝向' + Math.round(p.heading) + '°';
    }

    if (moved) this._emit('move', { lat: s.lat, lon: s.lon, state: this.getState() });
    this._emit('locate', this.getState());
    return { ok: true, moved: moved, detail: p };
  };

  /* ============================================================
   * 太阳位置重算 + is_day 交叉校验
   * ============================================================ */
  P._recomputeSun = function () {
    var s = this.state;
    var p = sunPosition(new Date(), s.lat, s.lon);
    s.alt = p.alt;
    s.az = p.az;
    s.updatedAt = Date.now();

    // 修复：原包 is_day 取了从不使用。这里与太阳高度角做交叉校验，冲突时标出来
    var sunSaysDay = s.alt > 0;
    var mismatch = (s.isDay === 1) !== sunSaysDay;
    if (mismatch !== s.dayMismatch) {
      s.dayMismatch = mismatch;
      if (mismatch) this._emit('mismatch', { isDay: s.isDay, alt: s.alt, state: this.getState() });
    }
    return p;
  };

  P.sun = function (date) {
    return sunPosition(date || new Date(), this.state.lat, this.state.lon);
  };

  /* ============================================================
   * 主取数
   * ============================================================ */
  P.fetch = function (reason) {
    var self = this;
    var s = this.state;
    var o = this.o;

    if (s.inFlight) return Promise.resolve(false);
    s.inFlight = true;

    var seq = ++this._seq;
    s.lastError = null;

    // ① 同步读车机定位，拿到就直接用
    var loc = this.readNativeLocation();

    var url = o.urlWeather +
      '?latitude=' + s.lat.toFixed(4) +
      '&longitude=' + s.lon.toFixed(4) +
      '&current=weather_code,is_day' +
      '&daily=sunrise,sunset' +
      '&timezone=auto&forecast_days=1';

    // ② 请求天气
    return fetchJson(url, o.httpTimeout)
      .then(function (j) {
        if (seq !== self._seq) return false;          // 有更新的请求，丢弃旧响应

        var cur = j && j.current;
        if (cur) {
          s.code = (cur.weather_code == null ? 1 : +cur.weather_code);
          s.isDay = cur.is_day ? 1 : 0;
          s.kind = kindOf(s.code, o.fogAs);
          s.ready = true;
          s.fetchAt = Date.now();

          if (j.daily && j.daily.sunrise && j.daily.sunrise[0]) {
            s.sunrise = String(j.daily.sunrise[0]).slice(-5);
          }
          if (j.daily && j.daily.sunset && j.daily.sunset[0]) {
            s.sunset = String(j.daily.sunset[0]).slice(-5);
          }
        }
        self._recomputeSun();
        self.saveCache();
        self._emit('weather', self.getState());
        return true;
      })
      .catch(function (e) {
        // 失败不白屏：沿用缓存/默认码继续
        s.lastError = 'open-meteo: ' + ((e && e.message) || e);
        self._recomputeSun();
        self._emit('error', { stage: 'weather', error: s.lastError, state: self.getState() });
        self._emit('weather', self.getState());
        return false;
      })
      .then(function () {
        if (seq !== self._seq) return false;

        // ③ IP 回退闸门
        if (!o.useIpFallback) return false;
        if (s.sourceKind === 'native') return false;                     // 车机 GPS 已拿到 → 不走 IP
        if (Date.now() - (s.locAt || 0) < o.locTtl) return false;         // 定位还新鲜 → 不走 IP
        return self._ipFallback(seq);
      })
      .catch(function () { return false; })
      .then(function (done) {
        if (seq === self._seq) s.inFlight = false;
        self._emit('update', self.getState());
        return done;
      });
  };

  /** IP 定位回退（ipwho.is） */
  P._ipFallback = function (seq) {
    var self = this;
    var s = this.state;

    return fetchJson(this.o.urlIp, this.o.ipTimeout)
      .then(function (g) {
        if (seq != null && seq !== self._seq) return false;
        if (!(g && g.success && isNum(g.latitude) && isNum(g.longitude))) return false;

        s.lat = +g.latitude;
        s.lon = +g.longitude;
        s.city = g.city || s.city;
        s.source = 'IP 定位';
        s.sourceKind = 'ip';
        s.degraded = false;
        s.locAt = Date.now();
        self.saveCache();
        self._emit('locate', self.getState());

        self._seq++;              // 让旧 token 失效
        s.inFlight = false;       // 允许递归取数
        return self.fetch('after-ip');
      })
      .catch(function (e) {
        s.lastError = 'ipwho.is: ' + ((e && e.message) || e);
        self._emit('error', { stage: 'locate', error: s.lastError, state: self.getState() });
        return false;
      });
  };

  /* ============================================================
   * 车头朝向轮询（250ms）
   * ============================================================ */
  P.pollHeading = function () {
    var s = this.state;
    if (!s.on) return false;

    var raw = this._nativeGet();
    if (raw == null) return false;

    var p = parseNative(raw);
    if (!p || p.heading == null) return false;

    var d = Math.abs(((p.heading - s.heading + 540) % 360) - 180);
    if (d > 0.3 || !s.headingValid) {
      var first = !s.headingValid;
      if (first) s.headingSmooth = p.heading;
      s.heading = p.heading;
      s.headingValid = true;
      this._emit('heading', { heading: s.heading, first: first, state: this.getState() });
      return true;
    }
    return false;
  };

  /* ============================================================
   * 调度
   * ============================================================ */
  P.tick = function () {
    var s = this.state;
    if (!s.on || s.inFlight) return this;
    if (!s.ready || Date.now() - s.fetchAt > this.o.weatherTtl) {
      this.fetch('tick');
    } else {
      this._recomputeSun();
      this._emit('update', this.getState());
    }
    return this;
  };

  P._armTimers = function () {
    var self = this;
    this.stopTimers();

    if (this.o.tickEvery > 0) {
      this._timers.push(setInterval(function () { self.tick(); }, this.o.tickEvery));
    }
    if (this.o.headingPollMs > 0) {
      this._timers.push(setInterval(function () { self.pollHeading(); }, this.o.headingPollMs));
    }
    return this;
  };

  P.stopTimers = function () {
    for (var i = 0; i < this._timers.length; i++) {
      try { clearInterval(this._timers[i]); } catch (e) {}
    }
    this._timers = [];
    return this;
  };

  /** 开启现实模式 */
  P.start = function (opts) {
    if (opts) extend(this.o, opts);
    if (this.state.on) return this;
    this.state.on = true;

    this.loadCache();

    if (!this.state.ready || Date.now() - this.state.fetchAt > this.o.weatherTtl) {
      this.fetch('start');
    } else {
      this._recomputeSun();
      this._emit('update', this.getState());
    }

    this._armTimers();
    this._emit('start', this.getState());
    return this;
  };

  /** 关闭现实模式（清定时器，不删缓存） */
  P.stop = function () {
    this.state.on = false;
    this.stopTimers();
    this._emit('stop', this.getState());
    return this;
  };

  /** 手动刷新：触发原生重新定位 + 立即重新取数 */
  P.refreshLocation = function () {
    var n = this._native();
    if (n && typeof n.refreshLocation === 'function') {
      try { n.refreshLocation(); } catch (e) {}
    }
    this._seq++;                            // 让在途请求失效
    this.state.inFlight = false;
    return this.fetch('manual');
  };

  /** 申请定位权限（车机侧通过本地 adb 授权） */
  P.grantLocation = function () {
    var n = this._native();
    if (!n || typeof n.grantLocation !== 'function') {
      return { ok: false, reason: '仅车机可用｜无原生授权通道' };
    }
    try {
      n.grantLocation();
      return { ok: true };
    } catch (e) {
      return { ok: false, reason: 'grant failed: ' + ((e && e.message) || e) };
    }
  };

  /** 定位自检文本（对应原包 wxUpdateLocDiag 的数据部分，不含 DOM） */
  P.diagnose = function () {
    var raw = this._nativeGet();
    if (raw == null) {
      return { ok: false, text: '仅车机可用｜无原生定位桥接', color: '#8fa3b6' };
    }
    var p = parseNative(raw);
    if (!p) return { ok: false, text: '原生定位返回非法 JSON', color: '#ff8a8a' };

    var age = (p.ageMs != null) ? Math.round(p.ageMs / 1000) + 's前' : (p.ok ? '?' : '—');
    var lines = [
      (p.ok ? '定位正常' : '未取得定位') + '  权限' + (p.perm ? 'OK' : 'NO') + '  adb' + (p.adb ? 'OK' : 'NO'),
      p.ok ? ('纬度 ' + p.lat.toFixed(4) + '  经度 ' + p.lon.toFixed(4) + '  ±' + Math.round(p.acc || 0) + 'm')
           : ('状态 ' + (p.state || '—')),
      p.ok ? ('来源 ' + p.provider + ' · ' + age) : '—',
      p.heading != null ? ('车头朝向 ' + p.heading.toFixed(0) + '°') : '车头朝向 —（静止或传感器不可用）'
    ];

    return {
      ok: p.ok,
      perm: p.perm,
      adb: p.adb,
      text: lines.join('\n'),
      color: p.ok ? '#7fe0a8' : (p.perm ? '#ffcf7a' : '#ff8a8a'),
      raw: p
    };
  };

  /** state 快照（浅拷贝，防止外部直接改内部状态） */
  P.getState = function () {
    return extend({}, this.state);
  };

  /** 展示用摘要，可直接塞进 DOM 状态条 */
  P.describe = function () {
    var s = this.state;
    var rel = (s.az - (s.headingValid ? s.headingSmooth : 0)) % 360;
    if (rel < 0) rel += 360;
    return kindText(s.kind) + ' · ' + s.city +
      ' · 太阳 ' + s.alt.toFixed(1) + '°/' + Math.round(rel) + '°(相对车头)' +
      ' · 朝向' + Math.round(s.headingSmooth) + '°' +
      ' · ' + s.sunrise + '-' + s.sunset +
      (s.degraded ? ' · 定位降级(' + s.sourceKind + ')' : '');
  };

  return WxSource;
});
