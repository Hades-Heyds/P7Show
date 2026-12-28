/*
 * P7 SHOW — 小型新能源汽车号牌
 *
 * 固定按 GA 36 的 480×140 小型新能源号牌样式绘制，号码可自定义并保存在本地。
 * 3D 车牌在 p7biglight.glb 加载后挂到车模本身：前牌在前保险杠下方中央的白/黑分界处，
 * 后牌在后保险杠下方黑色饰板中央；两牌随车模旋转、缩放、倒影及 SR 3D 层一起显示。
 */
(function (root) {
  'use strict';

  var STORAGE_KEY = 'p7show_car_plate_v1';
  var DEFAULT_PLATE = '浙AA88888';
  // 31 个省级行政区简称（不含港澳台）。
  var PROVINCE_ABBR = '京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼';
  // 发牌机关代号及第二位序号位使用的字母均不使用 I、O。
  var LETTERS_NO_IO = 'ABCDEFGHJKLMNPQRSTUVWXYZ';
  // GA 36—2018 第 2 号修改单（2026-02-28 实施）小型新能源号牌序号：
  // 纯电：D/A/B/C/E/P/Q/R/S/T；非纯电：F/G/H/J/K/L/M/N。
  // 两种序号均为“第一位号段字母 + 第二位数字或字母 + 后四位数字”。
  var PURE_FIRST = 'DABCE PQRST'.replace(/ /g, '');
  var OTHER_FIRST = 'FGHJKLMN';
  var SECOND_ALLOWED = LETTERS_NO_IO + '0123456789';
  var TEX_W = 1440, TEX_H = 420, TEX_SCALE = 3; // 3 px/mm，480×140mm
  var PLATE_W = 0.48, PLATE_H = 0.14;            // Three.js 场景单位为米

  // 经用户提供的原车渲染照片校准（p7biglight.glb 根坐标系，未乘 model.position.y 偏移）：
  // 前牌贴在车头原有矩形牌照安装面上（该面 x≈±0.24m、y≈0.28~0.42m，中心 y=0.35）；
  // 后牌在尾门下方黑色饰板中央。
  var FRONT_Y = 0.350, FRONT_Z = -2.424, FRONT_BEND = 0.005;
  // 后保险杠中央原厂面板是平直的（边缘才是弧形收口）。用平面贴合，
  // 不再做横向内弯，否则两端会被原厂面板的边缘挡在车身后方。
  var REAR_Y = 0.395, REAR_Z = 2.416, REAR_BEND = 0;
  var REAR_TILT_X = -0.27;

  var state = { value: DEFAULT_PLATE, kind: 'pure' };
  var textureCanvas = null;
  var previewCanvas = null;
  var texture = null;
  var modelRef = null;
  var frontMesh = null;
  var rearMesh = null;
  var plateMat = null;
  var plateBrightness = 1.0;
  var scratch = null;
  var uiBound = false;

  function normalize(raw) {
    var s = (raw === null || raw === undefined) ? '' : String(raw);
    try { s = s.normalize('NFKC'); } catch (e) { /* older WebView */ }
    s = s.toUpperCase();
    // 允许输入时带圆点、短横线或空格；这些只是 3D 车牌上的间隔位置，不是号码一部分。
    s = s.replace(/[\s\u3000·•・.\-—_]+/g, '');
    // NFKC 之后的兜底（某些旧 WebView 对全角字母数字不做兼容分解）。
    s = s.replace(/[０-９Ａ-Ｚａ-ｚ]/g, function (ch) {
      return String.fromCharCode(ch.charCodeAt(0) - 0xFEE0);
    });
    return s;
  }

  function validate(raw) {
    var s = normalize(raw);
    if (!s) return { ok: false, value: s, message: '请输入车牌号码' };
    if (s.length !== 8) {
      return { ok: false, value: s, message: '小型新能源号牌应为8位：省份简称1位 + 城市字母1位 + 序号6位' };
    }
    if (PROVINCE_ABBR.indexOf(s.charAt(0)) < 0) {
      return { ok: false, value: s, message: '第1位应为省份简称，例如 粤、京、沪、苏' };
    }
    if (LETTERS_NO_IO.indexOf(s.charAt(1)) < 0) {
      return { ok: false, value: s, message: '第2位应为城市字母（A–Z，不含 I、O）' };
    }
    var first = s.charAt(2);
    var kind = PURE_FIRST.indexOf(first) >= 0 ? 'pure' : (OTHER_FIRST.indexOf(first) >= 0 ? 'other' : '');
    if (!kind) {
      return { ok: false, value: s, message: '第3位应为现行新能源号段字母（纯电 D/A/B/C/E/P/Q/R/S/T；非纯电 F/G/H/J/K/L/M/N）' };
    }
    if (SECOND_ALLOWED.indexOf(s.charAt(3)) < 0) {
      return { ok: false, value: s, message: '第4位应为数字或字母（字母不含 I、O）' };
    }
    if (!/^[0-9]{4}$/.test(s.slice(4))) {
      return { ok: false, value: s, message: '最后4位必须全部为数字' };
    }
    return { ok: true, value: s, kind: kind, kindText: kind === 'pure' ? '纯电动' : '非纯电动' };
  }

  function roundRectPath(ctx, x, y, w, h, r) {
    if (typeof ctx.roundRect === 'function') {
      ctx.beginPath();
      ctx.roundRect(x, y, w, h, r);
      return;
    }
    r = Math.min(r, w / 2, h / 2);
    ctx.beginPath();
    ctx.moveTo(x + r, y);
    ctx.lineTo(x + w - r, y);
    ctx.quadraticCurveTo(x + w, y, x + w, y + r);
    ctx.lineTo(x + w, y + h - r);
    ctx.quadraticCurveTo(x + w, y + h, x + w - r, y + h);
    ctx.lineTo(x + r, y + h);
    ctx.quadraticCurveTo(x, y + h, x, y + h - r);
    ctx.lineTo(x, y + r);
    ctx.quadraticCurveTo(x, y, x + r, y);
    ctx.closePath();
  }

  function getScratchContext() {
    if (!scratch) {
      scratch = document.createElement('canvas');
      scratch.width = 8;
      scratch.height = 8;
    }
    return scratch.getContext('2d');
  }

  // 用 RCG NEV（MIT）新能源车牌专用字形绘制。该字体的字符宽高比本身即接近号牌规范
  // （数字/字母约 43:90、汉字约 45:90），不再使用普通系统字体的粗黑体强行描粗。
  // 仍以实际墨迹外框做高度校准，最大宽度为字符槽宽。
  function drawPlateGlyph(ctx, ch, cx, cy, slotW, targetH, scale) {
    var FONT_STACK = '"P7ShowPlateFont","Noto Sans SC","Noto Sans CJK SC","Microsoft YaHei",sans-serif';
    var mctx = getScratchContext();
    var probePx = 200;
    mctx.font = '400 ' + probePx + 'px ' + FONT_STACK;
    var m = mctx.measureText(ch);
    var asc = m.actualBoundingBoxAscent, desc = m.actualBoundingBoxDescent;
    if (typeof asc !== 'number' || typeof desc !== 'number' || !(asc + desc > 0)) {
      asc = probePx * 0.74; desc = probePx * 0.08;
    }
    var fontPx = probePx * targetH / (asc + desc);
    mctx.font = '400 ' + fontPx.toFixed(2) + 'px ' + FONT_STACK;
    m = mctx.measureText(ch);
    var a = (typeof m.actualBoundingBoxAscent === 'number') ? m.actualBoundingBoxAscent : asc * fontPx / probePx;
    var d = (typeof m.actualBoundingBoxDescent === 'number') ? m.actualBoundingBoxDescent : desc * fontPx / probePx;
    var l = (typeof m.actualBoundingBoxLeft === 'number') ? m.actualBoundingBoxLeft : 0;
    var r = (typeof m.actualBoundingBoxRight === 'number') ? m.actualBoundingBoxRight : (m.width || fontPx * 0.6);
    var inkW = r + l;
    var sx = Math.min(1, slotW / inkW);
    var baseline = cy + (a - d) / 2;
    ctx.save();
    ctx.font = '400 ' + fontPx.toFixed(2) + 'px ' + FONT_STACK;
    ctx.textAlign = 'left';
    ctx.textBaseline = 'alphabetic';
    ctx.fillStyle = '#0a100c';
    ctx.shadowColor = 'rgba(0,0,0,0.30)';
    ctx.shadowBlur = 2.0 * scale;
    ctx.shadowOffsetX = 0.9 * scale;
    ctx.shadowOffsetY = 1.1 * scale;
    ctx.translate(cx, baseline);
    ctx.scale(sx, 1);
    ctx.fillText(ch, -(r - l) / 2, 0);
    ctx.restore();
  }

  // 新能源汽车号牌专用标识：绿色圆底，左侧彩色 E，右侧白色电插头。
  // 以标识圆心为原点、毫米为单位绘制；半径为 16mm（GB/参考式样的直径 32mm）。
  function drawNewEnergyBadge(ctx, cx, cy, radius, scale) {
    var TAU = Math.PI * 2;
    ctx.save();
    ctx.translate(cx * scale, cy * scale);
    ctx.scale(scale, scale);

    // 白色外圈 + 绿底。
    ctx.beginPath(); ctx.arc(0, 0, radius + 0.25, 0, TAU);
    ctx.fillStyle = '#f8fff9'; ctx.fill();
    ctx.save();
    ctx.beginPath(); ctx.arc(0, 0, radius - 0.85, 0, TAU); ctx.clip();
    var bgg = ctx.createLinearGradient(0, -radius, 0, radius);
    bgg.addColorStop(0, '#24ae65'); bgg.addColorStop(1, '#07914e');
    ctx.fillStyle = bgg; ctx.fillRect(-radius, -radius, radius * 2, radius * 2);

    // 左侧彩色 E（只在左半圆出现；由于圆标被裁切，形成官方样式中的彩色条带）。
    ctx.save();
    ctx.beginPath(); ctx.rect(-radius, -radius, 15.8, radius * 2); ctx.clip();
    ctx.fillStyle = '#2aa6df'; ctx.fillRect(-radius, -radius, 16, 6.4);      // 蓝
    ctx.fillStyle = '#e9378b'; ctx.fillRect(-radius, -radius + 6.4, 16, 5.3); // 洋红
    ctx.fillStyle = '#f2a11a'; ctx.fillRect(-radius, -radius + 11.7, 16, 2.0);
    ctx.fillStyle = '#fbdc42'; ctx.fillRect(-radius, -radius + 13.7, 16, 1.4);
    ctx.fillStyle = '#f09319'; ctx.fillRect(-radius, -radius + 15.1, 16, 2.2);
    ctx.fillStyle = '#e97d1d'; ctx.fillRect(-radius, -radius + 17.3, 16, 2.7);
    ctx.restore();

    // 白色插头（三个朝左的插脚 + 朝右的插头主体），压在彩色 E 的右侧。
    ctx.beginPath();
    ctx.moveTo(-3.6, -11.5);
    ctx.lineTo(2.6, -11.5);
    ctx.lineTo(10.1, -5.6);
    ctx.lineTo(11.8, 0);
    ctx.lineTo(10.1, 5.6);
    ctx.lineTo(2.6, 11.5);
    ctx.lineTo(-3.6, 11.5);
    ctx.lineTo(-3.6, 7.8);
    ctx.lineTo(-8.7, 7.8);
    ctx.lineTo(-8.7, 4.7);
    ctx.lineTo(-3.6, 4.7);
    ctx.lineTo(-3.6, 2.2);
    ctx.lineTo(-8.7, 2.2);
    ctx.lineTo(-8.7, -2.2);
    ctx.lineTo(-3.6, -2.2);
    ctx.lineTo(-3.6, -4.7);
    ctx.lineTo(-8.7, -4.7);
    ctx.lineTo(-8.7, -7.8);
    ctx.lineTo(-3.6, -7.8);
    ctx.closePath();
    ctx.fillStyle = '#f7fff9'; ctx.fill();
    ctx.lineWidth = 1.1; ctx.strokeStyle = '#13271d'; ctx.lineJoin = 'round'; ctx.stroke();
    ctx.restore();

    // 标识外围的深绿色细环。
    ctx.beginPath(); ctx.arc(0, 0, radius - 0.35, 0, TAU);
    ctx.lineWidth = 0.8; ctx.strokeStyle = 'rgba(4,94,52,0.72)'; ctx.stroke();
    ctx.restore();
  }

  function renderPlateCanvas(canvas, value) {
    if (!canvas) return;
    var ctx = canvas.getContext('2d');
    var S = TEX_SCALE;
    ctx.clearRect(0, 0, TEX_W, TEX_H);
    ctx.save();
    roundRectPath(ctx, 0, 0, TEX_W, TEX_H, 10 * S);
    ctx.clip();

    // 小型新能源号牌：白→浅绿→绿的纵向渐变底。
    var bg = ctx.createLinearGradient(0, 0, 0, TEX_H);
    bg.addColorStop(0, '#ffffff');
    bg.addColorStop(0.45, '#9de3ae');
    bg.addColorStop(0.76, '#36cd70');
    bg.addColorStop(1, '#00c550');
    ctx.fillStyle = bg; ctx.fillRect(0, 0, TEX_W, TEX_H);

    // 极淡的横向拉丝与斜向反光，让大屏缩放时仍有号牌反光膜的质感。
    ctx.save();
    ctx.globalAlpha = 0.032; ctx.fillStyle = '#ffffff';
    for (var ly = 0; ly < TEX_H; ly += 3) ctx.fillRect(0, ly, TEX_W, 1);
    ctx.restore();
    var sheen = ctx.createLinearGradient(0, 0, TEX_W, TEX_H);
    sheen.addColorStop(0, 'rgba(255,255,255,0.13)');
    sheen.addColorStop(0.28, 'rgba(255,255,255,0)');
    sheen.addColorStop(0.62, 'rgba(255,255,255,0)');
    sheen.addColorStop(0.82, 'rgba(255,255,255,0.065)');
    sheen.addColorStop(1, 'rgba(255,255,255,0)');
    ctx.fillStyle = sheen; ctx.fillRect(0, 0, TEX_W, TEX_H);
    ctx.restore();

    // 字符位置：15.5 | 45省 | 9 | 43城市字母 | 49圆标 | 43×6序号（间隔9）| 15.5。
    drawPlateGlyph(ctx, value.charAt(0), 38 * S, 70 * S, 45 * S, 90 * S, S);
    drawPlateGlyph(ctx, value.charAt(1), 91 * S, 70 * S, 43 * S, 90 * S, S);
    drawNewEnergyBadge(ctx, 137, 70, 16, S);
    for (var i = 0; i < 6; i++) {
      drawPlateGlyph(ctx, value.charAt(2 + i), (183 + 52 * i) * S, 70 * S, 43 * S, 90 * S, S);
    }

    // 四个 18×6mm 胶囊形安装孔。
    ctx.fillStyle = '#223228';
    var hx = [120, 360], hy = [12.5, 127.5];
    for (var yi = 0; yi < hy.length; yi++) {
      for (var xi = 0; xi < hx.length; xi++) {
        roundRectPath(ctx, (hx[xi] - 9) * S, (hy[yi] - 3) * S, 18 * S, 6 * S, 3 * S);
        ctx.fill();
      }
    }

    // 黑色边框（不随文字投影）。
    ctx.save();
    ctx.shadowColor = 'transparent';
    ctx.strokeStyle = '#151b17';
    ctx.lineWidth = 3.4 * S;
    roundRectPath(ctx, 2.95 * S, 2.95 * S, (480 - 5.9) * S, (140 - 5.9) * S, 7.05 * S);
    ctx.stroke();
    ctx.restore();
  }

  function loadStored() {
    try {
      if (typeof localStorage !== 'undefined') {
        var saved = localStorage.getItem(STORAGE_KEY);
        var v = validate(saved);
        if (v.ok) return v;
      }
    } catch (e) { /* file:// localStorage may be disabled in some WebViews */ }
    return validate(DEFAULT_PLATE);
  }

  function saveStored(value) {
    try { if (typeof localStorage !== 'undefined') localStorage.setItem(STORAGE_KEY, value); } catch (e) { }
  }

  function ensureTexture() {
    if (texture || !root.THREE) return;
    texture = new root.THREE.CanvasTexture(textureCanvas);
    texture.name = 'P7Show_NEV_Plate_Texture';
    if ('encoding' in texture && root.THREE.sRGBEncoding !== undefined) texture.encoding = root.THREE.sRGBEncoding;
    if ('colorSpace' in texture && root.THREE.SRGBColorSpace !== undefined) texture.colorSpace = root.THREE.SRGBColorSpace;
    texture.generateMipmaps = true;
    texture.minFilter = root.THREE.LinearMipmapLinearFilter;
    texture.magFilter = root.THREE.LinearFilter;
    texture.anisotropy = 8;
    texture.needsUpdate = true;
  }

  function refreshPreview() {
    if (!previewCanvas || !textureCanvas) return;
    var pctx = previewCanvas.getContext('2d');
    pctx.clearRect(0, 0, previewCanvas.width, previewCanvas.height);
    pctx.drawImage(textureCanvas, 0, 0, previewCanvas.width, previewCanvas.height);
  }

  function setUiMessage(text, cls) {
    var el = document.getElementById('carPlateMsg');
    if (!el) return;
    el.textContent = text || '';
    el.className = cls || '';
  }

  function describe(v) {
    return '已应用 · ' + v.value + ' · 小型新能源（' + v.kindText + '）';
  }

  function applyValue(value, persist) {
    var v = validate(value);
    if (!v.ok) {
      setUiMessage('输入有误：' + v.message, 'err');
      return v;
    }
    state.value = v.value;
    state.kind = v.kind;
    renderPlateCanvas(textureCanvas, state.value);
    if (texture) texture.needsUpdate = true;
    if (persist) saveStored(state.value);
    refreshPreview();
    setUiMessage(describe(v), 'ok');
    return v;
  }

  function bindUi() {
    if (uiBound || typeof document === 'undefined') return;
    uiBound = true;
    previewCanvas = document.getElementById('carPlatePreview');
    var input = document.getElementById('carPlateInput');
    var reset = document.getElementById('carPlateResetBtn');
    if (previewCanvas) {
      previewCanvas.width = 960;
      previewCanvas.height = 280;
    }
    refreshPreview();
    if (input) {
      input.value = state.value;
      input.addEventListener('input', function () {
        var v = validate(input.value);
        if (v.ok) applyValue(input.value, true);
        else setUiMessage('输入有误：' + v.message, 'err');
      });
      input.addEventListener('blur', function () {
        // 合法输入（含带「·」的粘贴内容）失焦后统一显示为无分隔符的8位号码。
        var v = validate(input.value);
        if (v.ok) {
          input.value = v.value;
          if (v.value !== state.value) applyValue(v.value, true);
        }
      });
      input.addEventListener('keydown', function (ev) {
        if (ev && (ev.key === 'Enter' || ev.key === 'NumpadEnter')) {
          if (ev.preventDefault) ev.preventDefault();
          var v = validate(input.value);
          if (v.ok) { applyValue(v.value, true); input.value = v.value; try { input.blur(); } catch (e) { } }
          else setUiMessage('输入有误：' + v.message, 'err');
        }
      });
    }
    if (reset) {
      reset.addEventListener('click', function (ev) {
        if (ev && ev.preventDefault) ev.preventDefault();
        if (input) input.value = DEFAULT_PLATE;
        applyValue(DEFAULT_PLATE, true);
      });
    }
    setUiMessage(describe(validate(state.value)), 'ok');
  }

  function makeCurvedPlateGeometry(front, bend) {
    var T = root.THREE;
    var geo = new T.PlaneGeometry(PLATE_W, PLATE_H, 24, 2);
    if (front) geo.rotateY(Math.PI); // 朝车头（模型本地 -Z）不镜像文字
    var pos = geo.attributes.position;
    var half = PLATE_W / 2;
    for (var i = 0; i < pos.count; i++) {
      var nx = pos.getX(i) / half;
      pos.setZ(i, pos.getZ(i) + (front ? 1 : -1) * bend * nx * nx);
    }
    pos.needsUpdate = true;
    geo.computeVertexNormals();
    geo.computeBoundingBox();
    geo.computeBoundingSphere();
    return geo;
  }

  function attach(model) {
    if (!model) return false;
    if (modelRef === model && frontMesh && rearMesh) return true;
    var T = root.THREE;
    if (!T) return false;
    ensureTexture();
    if (!texture) return false;
    // 偶发重复进入时先清理旧挂件，避免同车叠两层。
    if (frontMesh && frontMesh.parent) frontMesh.parent.remove(frontMesh);
    if (rearMesh && rearMesh.parent) rearMesh.parent.remove(rearMesh);
    var mat = new T.MeshBasicMaterial({
      map: texture,
      transparent: true,
      alphaTest: 0.12,
      depthWrite: true,
      side: T.DoubleSide,
      toneMapped: false
    });
    mat.name = 'P7Show_NEV_Plate_Material';
    mat.polygonOffset = true;
    mat.polygonOffsetFactor = -2;
    mat.polygonOffsetUnits = -2;
    mat.color.setScalar(plateBrightness);
    plateMat = mat;
    var fgeo = makeCurvedPlateGeometry(true, FRONT_BEND);
    var rgeo = makeCurvedPlateGeometry(false, REAR_BEND);
    frontMesh = new T.Mesh(fgeo, mat);
    frontMesh.name = 'car_plate_front';
    frontMesh.position.set(0, FRONT_Y, FRONT_Z);
    frontMesh.frustumCulled = false;
    frontMesh.userData.p7showCarPlate = 'front';
    rearMesh = new T.Mesh(rgeo, mat);
    rearMesh.name = 'car_plate_rear';
    rearMesh.position.set(0, REAR_Y, REAR_Z);
    rearMesh.rotation.x = REAR_TILT_X;
    rearMesh.frustumCulled = false;
    rearMesh.userData.p7showCarPlate = 'rear';
    // 挂在 gltf.scene 根节点；与车体同矩阵，随车、倒影和 SR 3D 层同步。
    model.add(frontMesh);
    model.add(rearMesh);
    modelRef = model;
    return true;
  }

  function initCanvas() {
    textureCanvas = document.createElement('canvas');
    textureCanvas.width = TEX_W;
    textureCanvas.height = TEX_H;
    state.value = loadStored().value;
    state.kind = validate(state.value).kind;
    renderPlateCanvas(textureCanvas, state.value);
    ensureTexture();
  }

  function refreshAfterPlateFont() {
    if (!textureCanvas) return;
    renderPlateCanvas(textureCanvas, state.value);
    if (texture) texture.needsUpdate = true;
    refreshPreview();
  }

  function loadPlateFont() {
    if (typeof document === 'undefined' || !document.fonts) return;
    try {
      if (document.fonts.load) {
        document.fonts.load('400 300px "P7ShowPlateFont"', '浙AA88888').then(function () {
          refreshAfterPlateFont();
        }).catch(function () { /* 字体文件异常时保留系统字体回退 */ });
      }
      if (document.fonts.ready && document.fonts.ready.then) {
        document.fonts.ready.then(function () { refreshAfterPlateFont(); });
      }
    } catch (e) { }
  }

  var api = {
    version: '1.0.0',
    DEFAULT_PLATE: DEFAULT_PLATE,
    storageKey: STORAGE_KEY,
    normalize: normalize,
    validate: validate,
    get: function () { return state.value; },
    set: function (value) {
      var v = applyValue(value, true);
      if (v.ok && typeof document !== 'undefined') {
        var input = document.getElementById('carPlateInput');
        if (input) input.value = v.value;
      }
      return v;
    },
    attach: attach,
    setBrightness: function (v) {
      var n = Number(v);
      if (!isFinite(n)) return;
      plateBrightness = Math.max(0.05, Math.min(1.5, n));
      if (plateMat && plateMat.color) plateMat.color.setScalar(plateBrightness);
    }
  };
  root.__P7CarPlate = api;
  if (typeof module !== 'undefined' && module.exports) module.exports = api;

  if (typeof document !== 'undefined' && document.getElementById) {
    initCanvas();
    bindUi();
    loadPlateFont();
  }
})(typeof window !== 'undefined' ? window : globalThis);
