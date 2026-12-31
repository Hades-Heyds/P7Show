// 3D scenery module for P7Show v2.3.1 · Twilight Edition
// Preserves 100% of v2.3.1 native features (SR, Minimap, Weather, TPMS, Customizer, GPS sky heading).
const SKIES = {
  night: {
    sky: [[0,'#02050d'],[.58,'#040c1e'],[.76,'#091834'],[.88,'#152d52'],[.96,'#2d4a70'],[1,'#4d6b8e']],
    glow: [[.74,'#ffcf9a',.34,.36,.13],[.30,'#6d8fc0',.20,.38,.18]],
    haze: '#5c789e', hazeA: .30, line: .20,
    cloud: { cover:.28, alpha:.24, lit:'#2b4570', shade:'#071024', stretch:2.4, size:1.1, seed:41 },
    ridge: '#16233b',
    ground: { far:'#283a56', mid:'#0f1a2d', near:'#04070f', sheen:'#9ab4d6', sheenA:.18, tex:.14, glint:0, sunDir:[.65,.18,-.74] },
    pool: ['#8eb0dd',.07], stars: true, grain: .028
  },
  morning: {
    sky: [[0,'#3b68a3'],[.56,'#4d78ad'],[.74,'#7fa2cc'],[.86,'#bcc8de'],[.94,'#eccdb8'],[1,'#ffe4c4']],
    glow: [[.30,'#fff1d4',.80,.36,.16],[.30,'#ffd2a4',.48,.18,.08]],
    haze: '#fae0c6', hazeA: .46, line: .28,
    cloud: { cover:.42, alpha:.78, lit:'#fff4e6', shade:'#8f97b5', stretch:1.9, size:1.0, seed:7 },
    ridge: '#a59aa6',
    ground: { far:'#ccb8b0', mid:'#6e6972', near:'#2d2c35', sheen:'#ffe1c0', sheenA:.24, tex:.13, glint:.14, sunDir:[-.65,.22,-.72] },
    pool: ['#fff0dc',.05], grain: .022
  },
  daylight: {
    sky: [[0,'#134e9c'],[.56,'#1f62b4'],[.74,'#3f86d2'],[.86,'#7eb6e6'],[.95,'#c7e2f4'],[1,'#eef6fa']],
    glow: [[.62,'#ffffff',.40,.42,.15],[.15,'#ffffff',.25,.35,.22]],
    haze: '#eaf3f9', hazeA: .45, line: .22,
    cloud: { cover:.44, alpha:.95, lit:'#ffffff', shade:'#96aec9', stretch:1.5, size:.95, seed:3 },
    ridge: '#a4b2c0',
    ground: { far:'#c7d3dc', mid:'#6c757e', near:'#2e343c', sheen:'#e8f3fb', sheenA:.22, tex:.13, glint:0, sunDir:[.4,.55,-.72] },
    pool: ['#ffffff',.045], grain: .02
  },
  twilight: {
    sky: [[0,'#111433'],[.58,'#1b1d45'],[.74,'#423b70'],[.85,'#8e5984'],[.94,'#e8886e'],[1,'#ffc685']],
    glow: [[.78,'#ffd79a',.82,.38,.15],[.78,'#ff9a6a',.48,.20,.08]],
    haze: '#f3b78b', hazeA: .42, line: .32,
    cloud: { cover:.48, alpha:.86, lit:'#ffb487', shade:'#3b2e54', stretch:2.6, size:1.0, seed:23 },
    ridge: '#4a3546',
    ground: { far:'#9b6e6d', mid:'#3e2e3d', near:'#141019', sheen:'#ffbd8a', sheenA:.26, tex:.13, glint:.18, sunDir:[.74,.16,-.65] },
    pool: ['#ffcfa6',.05], grain: .025
  }
};

// 雨/雪天气统一阴天穹顶：相同厚云层结构，无星空与日出日落暖光，四个时段仅按整体明亮度变化
const OVERCAST_SKIES = {
  night: {
    sky: [[0,'#0e1522'],[.56,'#151f30'],[.76,'#1f2c40'],[.90,'#29384e'],[1,'#33445c']],
    glow: [],
    haze: '#33445c', hazeA: .50, line: .14,
    cloud: { cover:.78, alpha:.84, lit:'#3c4d66', shade:'#111824', stretch:2.0, size:1.05, seed:19 },
    ridge: '#1f2a3a',
    ground: { far:'#273344', mid:'#151d29', near:'#090d14', sheen:'#5e7390', sheenA:.14, tex:.14, glint:0, sunDir:[0,.8,-.6] },
    pool: ['#4c607c',.05], stars: false, grain: .024
  },
  twilight: {
    sky: [[0,'#27303d'],[.56,'#343f4f'],[.76,'#465263'],[.90,'#586577'],[1,'#6b788a']],
    glow: [],
    haze: '#687586', hazeA: .52, line: .14,
    cloud: { cover:.78, alpha:.88, lit:'#727f91', shade:'#2f3846', stretch:2.0, size:1.05, seed:19 },
    ridge: '#3c4552',
    ground: { far:'#55606e', mid:'#2b323c', near:'#12161c', sheen:'#8896a8', sheenA:.14, tex:.14, glint:0, sunDir:[0,.8,-.6] },
    pool: ['#7d8b9e',.04], stars: false, grain: .024
  },
  morning: {
    sky: [[0,'#576576'],[.56,'#6f7d8e'],[.76,'#8a97a6'],[.90,'#a2aebc'],[1,'#b6c0cc']],
    glow: [],
    haze: '#b2bcc8', hazeA: .56, line: .15,
    cloud: { cover:.78, alpha:.90, lit:'#c2cbd5', shade:'#667382', stretch:2.0, size:1.05, seed:19 },
    ridge: '#788492',
    ground: { far:'#96a0ac', mid:'#505964', near:'#232931', sheen:'#c8d2dc', sheenA:.16, tex:.13, glint:0, sunDir:[0,.8,-.6] },
    pool: ['#c0cad4',.04], stars: false, grain: .022
  },
  daylight: {
    sky: [[0,'#6e7d8f'],[.56,'#8795a5'],[.76,'#a4b0be'],[.90,'#bcc6d1'],[1,'#cfd7e0']],
    glow: [],
    haze: '#cad2dc', hazeA: .58, line: .16,
    cloud: { cover:.78, alpha:.92, lit:'#dce3eb', shade:'#7c8998', stretch:2.0, size:1.05, seed:19 },
    ridge: '#8f9ba8',
    ground: { far:'#b1bac4', mid:'#616b76', near:'#2b3139', sheen:'#dfe6ee', sheenA:.18, tex:.13, glint:0, sunDir:[0,.8,-.6] },
    pool: ['#d6dee6',.04], stars: false, grain: .020
  }
};

const hex = c => [parseInt(c.substr(1,2),16),parseInt(c.substr(3,2),16),parseInt(c.substr(5,2),16)];
const clamp01 = v => v < 0 ? 0 : v > 1 ? 1 : v;
const smooth = (a,b,v) => { const t = clamp01((v-a)/(b-a)); return t*t*(3-2*t); };

function makeNoise(seed) {
  const hash = (x,y) => {
    let h = (Math.imul(x,374761393) + Math.imul(y,668265263) + Math.imul(seed,1442695041)) | 0;
    h = Math.imul(h ^ (h >>> 13), 1274126177); h ^= h >>> 16;
    return (h >>> 0) / 4294967296;
  };
  const noise = (x,y) => {
    const ix = Math.floor(x), iy = Math.floor(y), fx = x-ix, fy = y-iy;
    const ux = fx*fx*(3-2*fx), uy = fy*fy*(3-2*fy);
    const a = hash(ix,iy), b = hash(ix+1,iy), c = hash(ix,iy+1), d = hash(ix+1,iy+1);
    return a + (b-a)*ux + (c-a)*uy + (a-b-c+d)*ux*uy;
  };
  noise.fbm = (x,y,oct,lod) => {
    let sum = 0, amp = .5, f = 1, norm = 0;
    for (let o = 0; o < oct; o++) {
      const wgt = lod ? clamp01(1/(f*lod)/1.5 - .5) : 1;
      sum += amp * (wgt * noise(x*f + o*17.13, y*f - o*9.71) + (1-wgt) * .5);
      norm += amp; amp *= .5; f *= 2.03;
    }
    return sum / norm;
  };
  return noise;
}

let grainTile = null;
function getGrain() {
  if (grainTile) return grainTile;
  grainTile = document.createElement('canvas');
  grainTile.width = grainTile.height = 256;
  const c = grainTile.getContext('2d'), im = c.createImageData(256,256);
  let s = 99991;
  for (let i = 0; i < im.data.length; i += 4) {
    s = s * 16807 % 2147483647;
    const v = 128 + ((s / 2147483647) - .5) * 190;
    im.data[i] = im.data[i+1] = im.data[i+2] = v; im.data[i+3] = 255;
  }
  c.putImageData(im,0,0);
  return grainTile;
}

const skyTexCache = {};
const overcastEnvCache = {};
let overcastPmrem = null;
let envBlendState = null;

// 实时 CubeUV 环境贴图 GPU 线性融合（PMREMGenerator 产出的所有贴图共享同一 2D CubeUV 排布，
// 单次全屏 quad 混合 <0.2ms，实现车漆/玻璃/轮毂反光随时间与天气 60fps 丝滑过渡）
function ensureEnvBlend(w, h, type) {
  if (envBlendState && envBlendState.w === w && envBlendState.h === h && envBlendState.type === type) {
    return envBlendState;
  }
  if (envBlendState) {
    try { envBlendState.rt.dispose(); envBlendState.snap.dispose(); envBlendState.mat.dispose(); } catch (e) {}
  }
  const makeRT = () => {
    const rt = new THREE.WebGLRenderTarget(w, h, {
      type: type || THREE.HalfFloatType,
      format: THREE.RGBAFormat,
      minFilter: THREE.LinearFilter,
      magFilter: THREE.LinearFilter,
      depthBuffer: false,
      stencilBuffer: false,
      generateMipmaps: false
    });
    rt.texture.mapping = THREE.CubeUVReflectionMapping;
    rt.texture.encoding = THREE.LinearEncoding;
    rt.texture.generateMipmaps = false;
    rt.texture.minFilter = THREE.LinearFilter;
    rt.texture.magFilter = THREE.LinearFilter;
    return rt;
  };
  const mat = new THREE.ShaderMaterial({
    uniforms: {
      uA: { value: null },
      uB: { value: null },
      uMix: { value: 0 }
    },
    vertexShader: 'varying vec2 vUv; void main(){ vUv = uv; gl_Position = vec4(position.xy, 0.0, 1.0); }',
    fragmentShader: 'uniform sampler2D uA, uB; uniform float uMix; varying vec2 vUv; void main(){ gl_FragColor = mix(texture2D(uA, vUv), texture2D(uB, vUv), uMix); }',
    depthTest: false,
    depthWrite: false,
    toneMapped: false
  });
  const sc = new THREE.Scene();
  const cam = new THREE.OrthographicCamera(-1, 1, 1, -1, 0, 1);
  sc.add(new THREE.Mesh(new THREE.PlaneGeometry(2, 2), mat));
  envBlendState = { w, h, type, rt: makeRT(), snap: makeRT(), mat, sc, cam };
  return envBlendState;
}

function renderEnvMix(renderer, rtTarget, envA, envB, mixVal) {
  const prevRT = renderer.getRenderTarget();
  const prevTM = renderer.toneMapping;
  const prevEnc = renderer.outputEncoding;
  const prevAutoClear = renderer.autoClear;
  try {
    envBlendState.mat.uniforms.uA.value = envA;
    envBlendState.mat.uniforms.uB.value = envB;
    envBlendState.mat.uniforms.uMix.value = mixVal;
    renderer.toneMapping = THREE.NoToneMapping;
    renderer.outputEncoding = THREE.LinearEncoding;
    renderer.autoClear = false;
    renderer.setRenderTarget(rtTarget);
    renderer.render(envBlendState.sc, envBlendState.cam);
  } finally {
    renderer.setRenderTarget(prevRT);
    renderer.toneMapping = prevTM;
    renderer.outputEncoding = prevEnc;
    renderer.autoClear = prevAutoClear;
  }
}

function snapshotEnvMap(renderer, envTex) {
  if (!renderer || !envTex || !envTex.image || !envTex.image.width || !envTex.image.height) return envTex;
  try {
    const st = ensureEnvBlend(envTex.image.width, envTex.image.height, envTex.type);
    if (envTex === st.rt.texture) {
      renderEnvMix(renderer, st.snap, st.rt.texture, st.rt.texture, 0);
      return st.snap.texture;
    }
    return envTex;
  } catch (e) { return envTex; }
}

function blendEnvMaps(renderer, envA, envB, mixVal) {
  if (!renderer || !envA || !envB || !envA.image || !envB.image) return null;
  const w = envB.image.width, h = envB.image.height;
  if (!(w > 0 && h > 0) || envA.image.width !== w || envA.image.height !== h) return null;
  try {
    const st = ensureEnvBlend(w, h, envB.type);
    renderEnvMix(renderer, st.rt, envA, envB, clamp01(mixVal));
    st.rt.texture.mapping = THREE.CubeUVReflectionMapping;
    return st.rt.texture;
  } catch (e) { return null; }
}

function buildOvercastEnv(renderer, key, wxKind) {
  if (!renderer || typeof THREE === 'undefined') return null;
  const mode = (wxKind === 'snow') ? 'snow' : 'rain';
  const k = OVERCAST_SKIES[key] ? key : 'daylight';
  const cacheKey = mode + ':' + k;
  if (overcastEnvCache[cacheKey]) return overcastEnvCache[cacheKey];

  // 保持接近正午的反射能量与高光对比度，让车漆在昼夜阴雨雪下都维持通透清漆质感（避免夜晚变暗发灰成磨砂），仅微调冷暖氛围色调
  const isSnow = (mode === 'snow');
  const lumBySky = isSnow
    ? { daylight: 1.00, morning: 0.96, twilight: 0.90, night: 0.86 }
    : { daylight: 1.00, morning: 0.93, twilight: 0.85, night: 0.78 };
  const tintBySky = {
    daylight: [1.00, 1.00, 1.00],
    morning:  [0.98, 1.00, 1.03],
    twilight: [0.95, 0.97, 1.05],
    night:    [0.88, 0.94, 1.08]
  };
  const lum = lumBySky[k] || 0.90;
  const tint = tintBySky[k] || [1, 1, 1];
  // 使用与 2K 晴天 HDR 相同的 2048×1024 尺寸，确保 PMREM CubeUV 贴图块排布像素级对齐，支持晴↔雨↔雪 GPU 无缝融合
  const w = 2048, h = 1024, hy = 512;
  const cv = document.createElement('canvas');
  cv.width = w; cv.height = h;
  const g = cv.getContext('2d');

  const rgb = (r, gr, b) => {
    const cl = v => Math.max(0, Math.min(255, Math.round(v)));
    return `rgb(${cl(r * lum * tint[0])},${cl(gr * lum * tint[1])},${cl(b * lum * tint[2])})`;
  };

  // 上半球：阴天柔和柔光箱天空（保留清晰天际明暗反差，使清漆层呈现通透高光带而非灰蒙磨砂）
  const topGrad = g.createLinearGradient(0, 0, 0, hy);
  if (isSnow) {
    topGrad.addColorStop(0.00, rgb(132, 148, 168));
    topGrad.addColorStop(0.48, rgb(184, 198, 214));
    topGrad.addColorStop(0.84, rgb(232, 240, 248));
    topGrad.addColorStop(1.00, rgb(250, 253, 255));
  } else {
    topGrad.addColorStop(0.00, rgb(110, 128, 148));
    topGrad.addColorStop(0.50, rgb(156, 172, 190));
    topGrad.addColorStop(0.85, rgb(208, 218, 230));
    topGrad.addColorStop(1.00, rgb(232, 240, 248));
  }
  g.fillStyle = topGrad;
  g.fillRect(0, 0, w, hy);

  // 阴天云层明暗起伏 + 顶部柔光反光带（让引擎盖、车顶与腰线在昼夜均有清晰通透的漆面流动高光）
  const noise = makeNoise(isSnow ? 31 : 19);
  for (let i = 0; i < 6; i++) {
    const cx = ((i + 0.35) / 6) * w;
    const cy = hy * (0.26 + 0.40 * noise(i * 1.7, 0.5));
    const rx = w * (0.15 + 0.07 * (i % 2));
    const ry = hy * 0.20;
    g.save();
    g.translate(cx, cy);
    g.scale(rx, ry);
    const rg = g.createRadialGradient(0, 0, 0, 0, 0, 1);
    const hi = isSnow ? 252 : 238;
    const cl = v => Math.max(0, Math.min(255, Math.round(v)));
    rg.addColorStop(0, `rgba(${cl(hi * lum * tint[0])},${cl(hi * lum * tint[1])},${cl(Math.min(255, (hi + 4) * lum * tint[2]))},0.36)`);
    rg.addColorStop(1, 'rgba(0,0,0,0)');
    g.fillStyle = rg;
    g.fillRect(-1, -1, 2, 2);
    g.restore();
  }

  // 下半球：深色地面对比（突出车身腰线立体感与清漆反光层次）
  const botGrad = g.createLinearGradient(0, hy, 0, h);
  if (isSnow) {
    botGrad.addColorStop(0.00, rgb(186, 198, 212));
    botGrad.addColorStop(0.20, rgb(96, 108, 124));
    botGrad.addColorStop(1.00, rgb(32, 40, 52));
  } else {
    botGrad.addColorStop(0.00, rgb(156, 166, 178));
    botGrad.addColorStop(0.18, rgb(62, 70, 82));
    botGrad.addColorStop(1.00, rgb(20, 26, 34));
  }
  g.fillStyle = botGrad;
  g.fillRect(0, hy, w, h - hy);

  const tex = new THREE.CanvasTexture(cv);
  tex.encoding = THREE.sRGBEncoding;
  tex.mapping = THREE.EquirectangularReflectionMapping;
  tex.needsUpdate = true;
  if (!overcastPmrem) {
    overcastPmrem = new THREE.PMREMGenerator(renderer);
    overcastPmrem.compileEquirectangularShader();
  }
  const envTex = overcastPmrem.fromEquirectangular(tex).texture;
  tex.dispose();
  overcastEnvCache[cacheKey] = envTex;
  return envTex;
}

function buildSkyTexture(key, overcast) {
  const cacheKey = overcast ? ('overcast:' + key) : key;
  if (skyTexCache[cacheKey]) return skyTexCache[cacheKey];
  const table = overcast ? OVERCAST_SKIES : SKIES;
  const cfg = table[key] || table.night;
  const w = 2048, h = 1024, y = 512;
  const cv = document.createElement('canvas');
  cv.width = w; cv.height = h;
  const g = cv.getContext('2d');
  let seed = 737;
  const rand = () => (seed = seed * 16807 % 2147483647) / 2147483647;
  const noise = makeNoise(cfg.cloud.seed);

  let grad = g.createLinearGradient(0, 0, 0, y);
  cfg.sky.forEach(([p, c]) => grad.addColorStop(p, c));
  g.fillStyle = grad; g.fillRect(0, 0, w, y);

  grad = g.createLinearGradient(0, y, 0, h);
  grad.addColorStop(0, cfg.ground.far);
  grad.addColorStop(.18, cfg.ground.mid);
  grad.addColorStop(1, cfg.ground.near);
  g.fillStyle = grad; g.fillRect(0, y, w, h - y);

  function glowWrap(gx, c, a, rx, ry) {
    for (const off of [-w, 0, w]) {
      g.save();
      g.translate(gx * w + off, y);
      g.scale(w * rx, y * ry * 2.0);
      const light = g.createRadialGradient(0, 0, 0, 0, 0, 1);
      light.addColorStop(0, c); light.addColorStop(.38, c + '88'); light.addColorStop(1, c + '00');
      g.globalAlpha = a; g.fillStyle = light; g.fillRect(-1, -1, 2, 2);
      g.restore();
    }
  }
  for (const [gx, c, a, rx, ry] of cfg.glow) glowWrap(gx, c, a, rx, ry);

  if (cfg.stars) {
    const star = (x, z, r, a) => {
      g.globalAlpha = a; g.fillStyle = '#eef6ff';
      g.beginPath(); g.arc(x, z, r, 0, Math.PI * 2); g.fill();
    };
    for (let i = 0; i < 1400; i++) {
      const x = rand() * w, z = y * (.50 + rand() * .47), fade = 1 - smooth(.82, .97, z / y);
      const r = (.32 + rand() ** 6 * 1.15);
      star(x, z, r, (.22 + rand() * .75) * fade);
      if (r > 0.95) {
        g.save(); g.translate(x, z);
        const lg = g.createRadialGradient(0, 0, 0, 0, 0, r * 3.8);
        lg.addColorStop(0, '#b9dcff'); lg.addColorStop(1, '#b9dcff00');
        g.globalAlpha = .25 * fade; g.fillStyle = lg;
        g.beginPath(); g.arc(0, 0, r * 3.8, 0, Math.PI * 2); g.fill();
        g.restore();
      }
    }
    for (let i = 0; i < 1200; i++) {
      const t = rand(), off = (rand() + rand() + rand() - 1.5) * y * .06;
      const x = t * w, z = y * (.72 + .12 * Math.sin(t * Math.PI * 2)) + off;
      if (z > 0 && z < y) star(x, z, .28 + rand() * .32, (.14 + rand() * .30) * (1 - smooth(.84, .96, z / y)));
    }
    g.globalAlpha = 1;
  }

  const cc = cfg.cloud, cw = 1024, ch = 256;
  const cloud = document.createElement('canvas'); cloud.width = cw; cloud.height = ch;
  const cctx = cloud.getContext('2d'), cim = cctx.createImageData(cw, ch), cd = cim.data;
  const lit = hex(cc.lit), shade = hex(cc.shade);
  const lo = .58 - cc.cover * .25;
  for (let j = 0; j < ch; j++) {
    const v = (j + .5) / ch;
    const elev = Math.max(.02, Math.cos(v * Math.PI * .5));
    const horizonFade = 1 - smooth(.84, .995, v) * .95;
    const rad = Math.sin(v * Math.PI * .5) / (elev + .12);
    const lod = (.008 + rad * .006) / cc.size;
    for (let i = 0; i < cw; i++) {
      const ang = ((i + .5) / cw) * Math.PI * 2;
      const px = Math.cos(ang) * rad * 0.85 / cc.size / cc.stretch;
      const pz = Math.sin(ang) * rad * 0.85 / cc.size;
      const warp = noise.fbm(px * .65 + 4.1, pz * .65 - 2.3, 3, lod * .6) - .5;
      const n = noise.fbm(px + warp * .85, pz + warp * .55, 5, lod);
      const dens = smooth(lo, lo + .13, n);
      const o = (j * cw + i) * 4;
      if (dens <= 0) { cd[o + 3] = 0; continue; }
      const n2 = noise.fbm(px + warp * .85 + .07, pz + warp * .55 - .07, 4, lod);
      const s = clamp01(.44 + (n2 - n) * 6.5 + dens * .24);
      cd[o] = lit[0] + (shade[0] - lit[0]) * s;
      cd[o + 1] = lit[1] + (shade[1] - lit[1]) * s;
      cd[o + 2] = lit[2] + (shade[2] - lit[2]) * s;
      cd[o + 3] = 255 * dens * cc.alpha * horizonFade;
    }
  }
  cctx.putImageData(cim, 0, 0);
  g.imageSmoothingEnabled = true; g.imageSmoothingQuality = 'high';
  g.drawImage(cloud, 0, 0, w, y);

  grad = g.createLinearGradient(0, y - 44, 0, y + 4);
  grad.addColorStop(0, cfg.haze + '00');
  grad.addColorStop(.72, cfg.haze + Math.round(cfg.hazeA * 125).toString(16).padStart(2, '0'));
  grad.addColorStop(1, cfg.haze + Math.round(cfg.hazeA * 255).toString(16).padStart(2, '0'));
  g.fillStyle = grad; g.fillRect(0, y - 44, w, 48);

  g.fillStyle = cfg.ridge; g.globalAlpha = .40;
  g.beginPath(); g.moveTo(0, y + 2);
  for (let x = 0; x <= w; x += 2) {
    const ang = (x / w) * Math.PI * 2;
    const m = noise.fbm(Math.cos(ang) * 3.4 + 5.1, Math.sin(ang) * 3.4 + 1.7, 4);
    g.lineTo(x, y - (1.5 + 9 * (m ** 2.0)));
  }
  g.lineTo(w, y + 2); g.fill();
  g.globalAlpha = 1;

  grad = g.createLinearGradient(0, y - 4, 0, y + 4);
  grad.addColorStop(0, cfg.haze + '00'); grad.addColorStop(.5, cfg.haze); grad.addColorStop(1, cfg.haze + '00');
  g.globalAlpha = cfg.line; g.fillStyle = grad; g.fillRect(0, y - 4, w, 8); g.globalAlpha = 1;

  g.save();
  g.globalCompositeOperation = 'overlay';
  g.fillStyle = g.createPattern(getGrain(), 'repeat');
  g.globalAlpha = cfg.grain; g.fillRect(0, 0, w, y);
  g.restore();

  const tex = new THREE.CanvasTexture(cv);
  tex.encoding = THREE.sRGBEncoding;
  tex.wrapS = THREE.RepeatWrapping;
  tex.wrapT = THREE.ClampToEdgeWrapping;
  tex.minFilter = THREE.LinearFilter;
  tex.magFilter = THREE.LinearFilter;
  tex.needsUpdate = true;
  skyTexCache[cacheKey] = tex;
  return tex;
}

let skyDomeMesh = null;
let skyDomePrevMesh = null;
let driveFloorMesh = null;
let driveFloorUniforms = null;
let groundMesh = null;
let groundUniforms = null;
let currentHorizonKey = null;
let currentHorizonOvercast = false;
let currentWeatherKind = 'clear';
let skyTransT = 1;
const SKY_TRANS_DUR = 1.1;
let gFrom = null, gTo = null;
let dFrom = null, dTo = null;
let snowFrom = null, snowTo = null;
let drvReflFrom = null, drvReflTo = null;
let chargeBackdropMesh = null;
let chargeFloorMesh = null;
let chargeBackdropUniforms = null;
let chargeSweepLight = null;
let chargeSweepTopLight = null;
let chargeWaveClock = 0;
let skyBlend = 1;
let chargeBlend = 0;
let drivingActive = false;
let drivingSpeedKph = 0;
let drvReflPhase = 0;
let drvReflAmt = 0;
let driveBlend = 0;
let snowBlend = 0;
let plateBright = 1.0;
let contactShadowMesh = null;
let horizonMode = 'sky'; // 'sky' | 'charge' | 'sr'

const SNOW_PALETTES = {
  daylight: { car: '#f7fbff', lift: 0.24 },
  morning:  { car: '#eef5fc', lift: 0.20 },
  twilight: { car: '#d5e2f2', lift: 0.16 },
  night:    { car: '#b6c9e0', lift: 0.14 }
};

const DRIVE_REFL_PALETTES = {
  morning:  { colA: '#fff4e0', colB: '#b4d8ff', strength: 0.42, sharp: 5.0, pad1: 0, pad2: 0 },
  daylight: { colA: '#ffffff', colB: '#d0e6ff', strength: 0.36, sharp: 4.5, pad1: 0, pad2: 0 },
  twilight: { colA: '#ffca88', colB: '#b09aff', strength: 0.58, sharp: 5.8, pad1: 0, pad2: 0 },
  night:    { colA: '#fff5e2', colB: '#7cb4ff', strength: 0.85, sharp: 7.0, pad1: 0, pad2: 0 }
};

const DRIVE_PALETTES = {
  daylight: { floor: '#ffffff', floorA: 0.24 },
  morning:  { floor: '#ffffff', floorA: 0.22 },
  twilight: { floor: '#a8c6eb', floorA: 0.16 },
  night:    { floor: '#7fa6d8', floorA: 0.14 }
};
function getDrivePalette(key, overcast) {
  if (overcast) {
    const isDark = (key === 'night' || key === 'twilight');
    return {
      floor: isDark ? '#9bb4d4' : '#ffffff',
      floorA: isDark ? 0.15 : 0.22
    };
  }
  return DRIVE_PALETTES[key] || DRIVE_PALETTES.night;
}

function initHorizon3D(scene) {
  if (skyDomeMesh) return;

  const skyGeo = new THREE.SphereGeometry(320, 48, 32);
  const prevSkyMat = new THREE.MeshBasicMaterial({
    map: buildSkyTexture('night'),
    side: THREE.BackSide,
    depthWrite: false,
    transparent: true,
    opacity: 1,
    fog: false,
    toneMapped: false
  });
  skyDomePrevMesh = new THREE.Mesh(skyGeo, prevSkyMat);
  skyDomePrevMesh.renderOrder = -9999;
  skyDomePrevMesh.frustumCulled = false;
  skyDomePrevMesh.visible = false;
  scene.add(skyDomePrevMesh);

  const skyMat = new THREE.MeshBasicMaterial({
    map: buildSkyTexture('night'),
    side: THREE.BackSide,
    depthWrite: false,
    transparent: true,
    opacity: 1,
    fog: false,
    toneMapped: false
  });
  skyDomeMesh = new THREE.Mesh(skyGeo, skyMat);
  skyDomeMesh.renderOrder = -9998;
  skyDomeMesh.frustumCulled = false;
  scene.add(skyDomeMesh);

  gFrom = {
    far: new THREE.Color('#283a56'), mid: new THREE.Color('#0f1a2d'), near: new THREE.Color('#04070f'),
    sheen: new THREE.Color('#9ab4d6'), pool: new THREE.Color('#8eb0dd'),
    sunDir: new THREE.Vector3(.65, .18, -.74).normalize(), params: new THREE.Vector4(.18, .14, 0, .07)
  };
  gTo = {
    far: new THREE.Color('#283a56'), mid: new THREE.Color('#0f1a2d'), near: new THREE.Color('#04070f'),
    sheen: new THREE.Color('#9ab4d6'), pool: new THREE.Color('#8eb0dd'),
    sunDir: new THREE.Vector3(.65, .18, -.74).normalize(), params: new THREE.Vector4(.18, .14, 0, .07)
  };

  window.__p7CarSnowU = window.__p7CarSnowU || {
    uCarSnow: { value: 0.0 },
    uCarSnowCol: { value: new THREE.Color('#eef5fc') },
    uCarSnowLift: { value: 0.16 },
    uDrvPhase: { value: 0.0 },
    uDrvAmt: { value: 0.0 },
    uDrvColA: { value: new THREE.Color('#fff4de') },
    uDrvColB: { value: new THREE.Color('#6ba8ff') },
    uDrvParams: { value: new THREE.Vector4(0.85, 7.0, 0.0, 0.0) }
  };
  if (!window.__p7CarSnowU.uDrvPhase) {
    window.__p7CarSnowU.uDrvPhase = { value: 0.0 };
    window.__p7CarSnowU.uDrvAmt = { value: 0.0 };
    window.__p7CarSnowU.uDrvColA = { value: new THREE.Color('#fff4de') };
    window.__p7CarSnowU.uDrvColB = { value: new THREE.Color('#6ba8ff') };
    window.__p7CarSnowU.uDrvParams = { value: new THREE.Vector4(0.85, 7.0, 0.0, 0.0) };
  }
  snowFrom = { car: new THREE.Color('#eef5fc'), lift: 0.16 };
  snowTo = { car: new THREE.Color('#eef5fc'), lift: 0.16 };
  drvReflFrom = { colA: new THREE.Color('#fff4de'), colB: new THREE.Color('#6ba8ff'), params: new THREE.Vector4(0.85, 7.0, 0.0, 0.0) };
  drvReflTo = { colA: new THREE.Color('#fff4de'), colB: new THREE.Color('#6ba8ff'), params: new THREE.Vector4(0.85, 7.0, 0.0, 0.0) };

  groundUniforms = {
    uFar: { value: new THREE.Color('#283a56') },
    uMid: { value: new THREE.Color('#0f1a2d') },
    uNear: { value: new THREE.Color('#04070f') },
    uSheen: { value: new THREE.Color('#9ab4d6') },
    uPool: { value: new THREE.Color('#8eb0dd') },
    uSunDir: { value: new THREE.Vector3(.65, .18, -.74).normalize() },
    uParams: { value: new THREE.Vector4(.18, .14, 0, .07) },
    uOpacity: { value: 1.0 }
  };
  const groundMat = new THREE.ShaderMaterial({
    uniforms: groundUniforms,
    depthWrite: false,
    transparent: true,
    toneMapped: false,
    vertexShader: `
      varying vec3 vWorldPos;
      void main() {
        vec4 wp = modelMatrix * vec4(position, 1.0);
        vWorldPos = wp.xyz;
        gl_Position = projectionMatrix * viewMatrix * wp;
      }
    `,
    fragmentShader: `
      uniform vec3 uFar, uMid, uNear, uSheen, uPool, uSunDir;
      uniform vec4 uParams;
      uniform float uOpacity;
      varying vec3 vWorldPos;
      float hash21(vec2 p) {
        p = fract(p * vec2(123.34, 456.21));
        p += dot(p, p + 45.32);
        return fract(p.x * p.y);
      }
      float vnoise(vec2 p) {
        vec2 i = floor(p), f = fract(p);
        vec2 u = f * f * (3.0 - 2.0 * f);
        float a = hash21(i), b = hash21(i + vec2(1.0, 0.0));
        float c = hash21(i + vec2(0.0, 1.0)), d = hash21(i + vec2(1.0, 1.0));
        return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
      }
      void main() {
        vec2 xz = vWorldPos.xz;
        float dist = length(xz);
        float camDist = length(vWorldPos - cameraPosition);
        float n1 = vnoise(xz * 0.35) - 0.5;
        float n2 = (vnoise(xz * 1.8 + 11.3) - 0.5) * smoothstep(90.0, 14.0, camDist);
        float n3 = (vnoise(xz * 8.5 + 27.1) - 0.5) * smoothstep(32.0, 5.0, camDist);
        float n4 = (vnoise(xz * 34.0 + 5.7) - 0.5) * smoothstep(14.0, 2.5, camDist);
        float tex = n1 * 0.34 + n2 * 0.28 + n3 * 0.22 + n4 * 0.16;

        float tMid = smoothstep(2.0, 22.0, dist);
        float tFar = smoothstep(16.0, 125.0, dist);
        vec3 col = mix(uNear, uMid, tMid);
        col = mix(col, uFar, tFar);
        col *= (1.0 + tex * uParams.y * 2.8);

        vec3 V = normalize(cameraPosition - vWorldPos);
        float fres = pow(1.0 - max(V.y, 0.0), 4.2);
        vec3 R = reflect(-V, normalize(vec3(tex * 0.08, 1.0, tex * 0.08)));
        float sunSpec = pow(max(dot(R, uSunDir), 0.0), 18.0);
        col += uSheen * (uParams.x * fres * (0.6 + 0.4 * smoothstep(6.0, 45.0, dist)) * (1.0 + tex * 1.1));
        col += uSheen * (uParams.z * sunSpec * smoothstep(4.0, 36.0, dist));

        float pool = exp(-dot(xz, xz) / 38.0) * uParams.w;
        col += uPool * pool;

        float alpha = (1.0 - smoothstep(170.0, 255.0, dist)) * uOpacity;
        gl_FragColor = vec4(col, alpha);
      }
    `
  });
  groundMesh = new THREE.Mesh(new THREE.CircleGeometry(260, 72), groundMat);
  groundMesh.rotation.x = -Math.PI / 2;
  groundMesh.position.y = -0.008;
  groundMesh.renderOrder = -50;
  scene.add(groundMesh);

  // D 档透明玻璃地板色板插值缓存与材质（保留 skyDomeMesh 真实穹顶，仅淡出静态地表纹理）
  dFrom = { floor: new THREE.Color('#7fa6d8'), floorA: 0.14 };
  dTo = { floor: new THREE.Color('#7fa6d8'), floorA: 0.14 };

  // D 档透明玻璃地板：无静态噪点纹理（消除“轮转地不动”割裂感），仅保留柔和半透玻璃光晕托住车身与阴影
  driveFloorUniforms = {
    uColor: { value: new THREE.Color('#ffffff') },
    uAlpha: { value: 0.22 },
    uOpacity: { value: 0.0 }
  };
  const driveFloorMat = new THREE.ShaderMaterial({
    uniforms: driveFloorUniforms,
    transparent: true,
    depthWrite: false,
    toneMapped: false,
    vertexShader: `
      varying vec3 vWorldPos;
      void main() {
        vec4 wp = modelMatrix * vec4(position, 1.0);
        vWorldPos = wp.xyz;
        gl_Position = projectionMatrix * viewMatrix * wp;
      }
    `,
    fragmentShader: `
      uniform vec3 uColor;
      uniform float uAlpha, uOpacity;
      varying vec3 vWorldPos;
      void main() {
        float r = length(vWorldPos.xz);
        // 柔和径向羽化透明玻璃面，边缘完全融入氛围背景，无硬边与静态纹路
        float radial = 1.0 - smoothstep(2.2, 17.5, r);
        float innerGlow = exp(-(r * r) / 28.0) * 0.65 + radial * 0.35;
        vec3 V = normalize(cameraPosition - vWorldPos);
        float fres = pow(1.0 - max(V.y, 0.0), 3.0) * 0.35;
        float a = clamp((innerGlow + fres * radial) * uAlpha, 0.0, 0.42) * uOpacity;
        gl_FragColor = vec4(uColor, a);
      }
    `
  });
  driveFloorMesh = new THREE.Mesh(new THREE.CircleGeometry(24, 64), driveFloorMat);
  driveFloorMesh.rotation.x = -Math.PI / 2;
  driveFloorMesh.position.y = -0.007;
  driveFloorMesh.renderOrder = -45;
  driveFloorMesh.visible = false;
  scene.add(driveFloorMesh);

  // Studio backlit emerald-green wall + dark floor for charging mode (sweeps front -> rear, tracing roofline & waist)
  chargeBackdropUniforms = {
    uSweepZ: { value: 16.5 },
    uSweepAmp: { value: 0 },
    uFade: { value: 0 }
  };
  const backGeo = new THREE.PlaneGeometry(46, 20);
  // Placed behind the car (-x side when camera is on +x side), facing +x
  backGeo.rotateY(Math.PI / 2);
  const backMat = new THREE.ShaderMaterial({
    uniforms: chargeBackdropUniforms,
    transparent: true,
    depthWrite: false,
    toneMapped: false,
    vertexShader: `
      varying vec3 vWorldPos;
      void main() {
        vec4 wp = modelMatrix * vec4(position, 1.0);
        vWorldPos = wp.xyz;
        gl_Position = projectionMatrix * viewMatrix * wp;
      }
    `,
    fragmentShader: `
      uniform float uSweepZ, uSweepAmp, uFade;
      varying vec3 vWorldPos;
      void main() {
        float y = vWorldPos.y;
        float z = vWorldPos.z;
        // Crisp studio horizon line right at y = 0: ultra-dark floor below, restrained emerald backlight above
        float aboveFloor = smoothstep(-0.02, 0.05, y);
        // Rich ambient emerald halo behind the car silhouette (always glows cleanly behind roofline & rear)
        float baseGlow = exp(-(z * z) / 28.0) * exp(-((y - 1.25) * (y - 1.25)) / 5.6);
        // Wide soft emerald light sweeping smoothly from far left of screen (+z) all the way off the right edge (-z)
        float dz = z - uSweepZ;
        float sweepGlow = exp(-(dz * dz) / 14.0) * exp(-((y - 1.15) * (y - 1.15)) / 4.8) * uSweepAmp;

        float g = (baseGlow * 0.78 + sweepGlow * 0.62) * aboveFloor;
        vec3 deep = vec3(0.004, 0.032, 0.018);
        vec3 emerald = vec3(0.08, 0.46, 0.25);
        vec3 bright = vec3(0.18, 0.70, 0.38);

        vec3 col = deep * aboveFloor + emerald * g + bright * pow(clamp(g, 0.0, 1.0), 1.8) * 0.32;
        float alpha = clamp(aboveFloor * (0.14 + g * 1.15) * uFade, 0.0, 1.0);
        gl_FragColor = vec4(col * uFade, alpha);
      }
    `
  });
  chargeBackdropMesh = new THREE.Mesh(backGeo, backMat);
  chargeBackdropMesh.position.set(-6.5, 4.5, 0);
  chargeBackdropMesh.renderOrder = -30;
  chargeBackdropMesh.visible = false;
  scene.add(chargeBackdropMesh);

  // Near-black studio floor with ONLY subtle diffused emerald bounce from the sweeping backlight behind the car
  const floorMat = new THREE.ShaderMaterial({
    uniforms: chargeBackdropUniforms,
    transparent: true,
    depthWrite: false,
    toneMapped: false,
    vertexShader: `
      varying vec3 vWorldPos;
      void main() {
        vec4 wp = modelMatrix * vec4(position, 1.0);
        vWorldPos = wp.xyz;
        gl_Position = projectionMatrix * viewMatrix * wp;
      }
    `,
    fragmentShader: `
      uniform float uSweepZ, uSweepAmp, uFade;
      varying vec3 vWorldPos;
      void main() {
        float x = vWorldPos.x;
        float z = vWorldPos.z;
        // Balanced subtle emerald sheen on the dark studio floor, with a soft shadow under/in front of the car
        float backProx = smoothstep(3.8, -6.5, x);
        float dz = z - uSweepZ;
        float bounce = (exp(-(z * z) / 26.0) * 0.48 + exp(-(dz * dz) / 14.0) * 0.62 * uSweepAmp) * pow(backProx, 1.28);
        // Car body softly blocks backlight onto the floor directly beneath and slightly in front (+x) of the car
        float underCar = exp(-((z * z) / 5.2)) * smoothstep(-1.1, 0.5, x) * (1.0 - smoothstep(1.1, 3.6, x));
        float shadow = 1.0 - 0.76 * underCar;
        vec3 col = vec3(0.016, 0.096, 0.052) * bounce * shadow;
        gl_FragColor = vec4(col, uFade);
      }
    `
  });
  chargeFloorMesh = new THREE.Mesh(new THREE.PlaneGeometry(50, 50), floorMat);
  chargeFloorMesh.rotation.x = -Math.PI / 2;
  chargeFloorMesh.position.y = -0.009;
  chargeFloorMesh.renderOrder = -25;
  chargeFloorMesh.visible = false;
  scene.add(chargeFloorMesh);

  // Focused top-side sweeping rim light that glides from front (+z) -> rear (-z), tracing hood, roofline & waist line!
  chargeSweepLight = new THREE.PointLight(0x88f5be, 0, 11, 1.6);
  chargeSweepLight.visible = false;
  scene.add(chargeSweepLight);
  chargeSweepTopLight = new THREE.DirectionalLight(0x6de6a8, 0);
  chargeSweepTopLight.position.set(1.2, 6.0, 0.4);
  chargeSweepTopLight.visible = false;
  scene.add(chargeSweepTopLight);
}

function setHorizonWeather(kind) {
  const next = (kind === 'rain' || kind === 'snow') ? kind : 'clear';
  const nextOvercast = (next === 'rain' || next === 'snow');
  const changed = (next !== currentWeatherKind);
  currentWeatherKind = next;
  if (changed && currentHorizonKey) {
    if (nextOvercast !== currentHorizonOvercast) paintHorizon(currentHorizonKey, true);
    if (typeof window.__p7OnWeatherChange === 'function') window.__p7OnWeatherChange(next);
  }
}

function paintHorizon(key, force) {
  const k = SKIES[key] ? key : 'night';
  const overcast = (currentWeatherKind === 'rain' || currentWeatherKind === 'snow');
  const cfg = (overcast ? OVERCAST_SKIES[k] : SKIES[k]) || SKIES.night;
  const nextTex = buildSkyTexture(k, overcast);
  if (!currentHorizonKey || !groundUniforms || !skyDomeMesh) {
    currentHorizonKey = k;
    currentHorizonOvercast = overcast;
    skyTransT = 1;
    if (skyDomeMesh && skyDomeMesh.material) {
      skyDomeMesh.material.map = nextTex;
      skyDomeMesh.material.needsUpdate = true;
    }
    if (skyDomePrevMesh) skyDomePrevMesh.visible = false;
    if (groundUniforms) {
      groundUniforms.uFar.value.set(cfg.ground.far);
      groundUniforms.uMid.value.set(cfg.ground.mid);
      groundUniforms.uNear.value.set(cfg.ground.near);
      groundUniforms.uSheen.value.set(cfg.ground.sheen);
      groundUniforms.uPool.value.set(cfg.pool[0]);
      groundUniforms.uSunDir.value.set(cfg.ground.sunDir[0], cfg.ground.sunDir[1], cfg.ground.sunDir[2]).normalize();
      groundUniforms.uParams.value.set(cfg.ground.sheenA, cfg.ground.tex, cfg.ground.glint, cfg.pool[1]);
      if (gTo) {
        gTo.far.copy(groundUniforms.uFar.value); gTo.mid.copy(groundUniforms.uMid.value); gTo.near.copy(groundUniforms.uNear.value);
        gTo.sheen.copy(groundUniforms.uSheen.value); gTo.pool.copy(groundUniforms.uPool.value);
        gTo.sunDir.copy(groundUniforms.uSunDir.value); gTo.params.copy(groundUniforms.uParams.value);
      }
    }
    const dp0 = getDrivePalette(k, overcast);
    if (driveFloorUniforms) {
      driveFloorUniforms.uColor.value.set(dp0.floor);
      driveFloorUniforms.uAlpha.value = dp0.floorA;
      if (dTo) {
        dTo.floor.copy(driveFloorUniforms.uColor.value);
        dTo.floorA = dp0.floorA;
      }
    }
    const sp0 = SNOW_PALETTES[k] || SNOW_PALETTES.daylight;
    if (window.__p7CarSnowU) {
      window.__p7CarSnowU.uCarSnowCol.value.set(sp0.car);
      window.__p7CarSnowU.uCarSnowLift.value = sp0.lift;
    }
    if (snowTo) {
      snowTo.car.set(sp0.car);
      snowTo.lift = sp0.lift;
    }
    const rp0 = DRIVE_REFL_PALETTES[k] || DRIVE_REFL_PALETTES.night;
    if (window.__p7CarSnowU && window.__p7CarSnowU.uDrvColA) {
      window.__p7CarSnowU.uDrvColA.value.set(rp0.colA);
      window.__p7CarSnowU.uDrvColB.value.set(rp0.colB);
      window.__p7CarSnowU.uDrvParams.value.set(rp0.strength, rp0.sharp, 0, 0);
    }
    if (drvReflTo) {
      drvReflTo.colA.set(rp0.colA);
      drvReflTo.colB.set(rp0.colB);
      drvReflTo.params.set(rp0.strength, rp0.sharp, 0, 0);
    }
    return;
  }
  if (!force && k === currentHorizonKey && overcast === currentHorizonOvercast) return;
  currentHorizonKey = k;
  currentHorizonOvercast = overcast;

  // Crossfade sky dome from current dominant sky texture -> new sky texture
  if (skyDomePrevMesh && skyDomeMesh) {
    if (skyTransT >= 0.45 || !skyDomePrevMesh.visible) {
      skyDomePrevMesh.material.map = skyDomeMesh.material.map;
      skyDomePrevMesh.material.needsUpdate = true;
    }
    skyDomePrevMesh.visible = true;
    skyDomeMesh.material.map = nextTex;
    skyDomeMesh.material.opacity = 0;
    skyDomeMesh.material.needsUpdate = true;
  }

  // Snapshot live ground state (even mid-transition) and smoothly glide to new ground palette
  if (gFrom && gTo && groundUniforms) {
    gFrom.far.copy(groundUniforms.uFar.value);
    gFrom.mid.copy(groundUniforms.uMid.value);
    gFrom.near.copy(groundUniforms.uNear.value);
    gFrom.sheen.copy(groundUniforms.uSheen.value);
    gFrom.pool.copy(groundUniforms.uPool.value);
    gFrom.sunDir.copy(groundUniforms.uSunDir.value);
    gFrom.params.copy(groundUniforms.uParams.value);

    gTo.far.set(cfg.ground.far);
    gTo.mid.set(cfg.ground.mid);
    gTo.near.set(cfg.ground.near);
    gTo.sheen.set(cfg.ground.sheen);
    gTo.pool.set(cfg.pool[0]);
    gTo.sunDir.set(cfg.ground.sunDir[0], cfg.ground.sunDir[1], cfg.ground.sunDir[2]).normalize();
    gTo.params.set(cfg.ground.sheenA, cfg.ground.tex, cfg.ground.glint, cfg.pool[1]);
  }
  const dpNext = getDrivePalette(k, overcast);
  if (dFrom && dTo && driveFloorUniforms) {
    dFrom.floor.copy(driveFloorUniforms.uColor.value);
    dFrom.floorA = driveFloorUniforms.uAlpha.value;
    dTo.floor.set(dpNext.floor);
    dTo.floorA = dpNext.floorA;
  }
  const spNext = SNOW_PALETTES[k] || SNOW_PALETTES.daylight;
  if (snowFrom && snowTo && window.__p7CarSnowU) {
    snowFrom.car.copy(window.__p7CarSnowU.uCarSnowCol.value);
    snowFrom.lift = window.__p7CarSnowU.uCarSnowLift.value;
    snowTo.car.set(spNext.car);
    snowTo.lift = spNext.lift;
  }
  const rpNext = DRIVE_REFL_PALETTES[k] || DRIVE_REFL_PALETTES.night;
  if (drvReflFrom && drvReflTo && window.__p7CarSnowU && window.__p7CarSnowU.uDrvColA) {
    drvReflFrom.colA.copy(window.__p7CarSnowU.uDrvColA.value);
    drvReflFrom.colB.copy(window.__p7CarSnowU.uDrvColB.value);
    drvReflFrom.params.copy(window.__p7CarSnowU.uDrvParams.value);
    drvReflTo.colA.set(rpNext.colA);
    drvReflTo.colB.set(rpNext.colB);
    drvReflTo.params.set(rpNext.strength, rpNext.sharp, 0, 0);
  }
  skyTransT = 0;
}

function setHorizonMode(mode) {
  const prev = horizonMode;
  horizonMode = mode || 'sky';
  if (horizonMode === 'charge' && prev !== 'charge') chargeWaveClock = 0.4;
}

function setHorizonDriving(on, speedKph) {
  drivingActive = !!on;
  if (!drivingActive) {
    drivingSpeedKph = 0;
  } else if (speedKph !== undefined && isFinite(Number(speedKph))) {
    drivingSpeedKph = Math.max(0, Math.min(300, Number(speedKph)));
  }
}

function updateHorizonFrame(camera, dt) {
  const tgtSky = horizonMode === 'sky' ? 1 : 0;
  const tgtChg = horizonMode === 'charge' ? 1 : 0;
  const tgtDrive = (horizonMode === 'sky' && drivingActive) ? 1 : 0;
  const tgtSnow = (horizonMode === 'sky' && currentWeatherKind === 'snow') ? 1 : 0;
  skyBlend += (tgtSky - skyBlend) * Math.min(1, dt * 2.6);
  chargeBlend += (tgtChg - chargeBlend) * Math.min(1, dt * 2.8);
  driveBlend += (tgtDrive - driveBlend) * Math.min(1, dt * 2.6);
  snowBlend += (tgtSnow - snowBlend) * Math.min(1, dt * 2.2);
  if (Math.abs(tgtSky - skyBlend) < 0.004) skyBlend = tgtSky;
  if (Math.abs(tgtChg - chargeBlend) < 0.004) chargeBlend = tgtChg;
  if (Math.abs(tgtDrive - driveBlend) < 0.004) driveBlend = tgtDrive;
  if (Math.abs(tgtSnow - snowBlend) < 0.004) snowBlend = tgtSnow;

  let skyMix = 1;
  if (skyTransT < 1) {
    skyTransT = Math.min(1, skyTransT + dt / SKY_TRANS_DUR);
    skyMix = skyTransT < 0.5
      ? 4 * skyTransT * skyTransT * skyTransT
      : 1 - Math.pow(-2 * skyTransT + 2, 3) / 2;
    if (groundUniforms && gFrom && gTo) {
      groundUniforms.uFar.value.lerpColors(gFrom.far, gTo.far, skyMix);
      groundUniforms.uMid.value.lerpColors(gFrom.mid, gTo.mid, skyMix);
      groundUniforms.uNear.value.lerpColors(gFrom.near, gTo.near, skyMix);
      groundUniforms.uSheen.value.lerpColors(gFrom.sheen, gTo.sheen, skyMix);
      groundUniforms.uPool.value.lerpColors(gFrom.pool, gTo.pool, skyMix);
      groundUniforms.uSunDir.value.lerpVectors(gFrom.sunDir, gTo.sunDir, skyMix).normalize();
      groundUniforms.uParams.value.lerpVectors(gFrom.params, gTo.params, skyMix);
    }
    if (driveFloorUniforms && dFrom && dTo) {
      driveFloorUniforms.uColor.value.lerpColors(dFrom.floor, dTo.floor, skyMix);
      driveFloorUniforms.uAlpha.value = dFrom.floorA + (dTo.floorA - dFrom.floorA) * skyMix;
    }
    if (snowFrom && snowTo && window.__p7CarSnowU) {
      window.__p7CarSnowU.uCarSnowCol.value.lerpColors(snowFrom.car, snowTo.car, skyMix);
      window.__p7CarSnowU.uCarSnowLift.value = snowFrom.lift + (snowTo.lift - snowFrom.lift) * skyMix;
    }
    if (drvReflFrom && drvReflTo && window.__p7CarSnowU && window.__p7CarSnowU.uDrvColA) {
      window.__p7CarSnowU.uDrvColA.value.lerpColors(drvReflFrom.colA, drvReflTo.colA, skyMix);
      window.__p7CarSnowU.uDrvColB.value.lerpColors(drvReflFrom.colB, drvReflTo.colB, skyMix);
      window.__p7CarSnowU.uDrvParams.value.lerpVectors(drvReflFrom.params, drvReflTo.params, skyMix);
    }
  }

  const dEase = driveBlend * driveBlend * (3 - 2 * driveBlend);
  const sEase = snowBlend * snowBlend * (3 - 2 * snowBlend);
  const spNow = (horizonMode === 'sky' && drivingActive && drivingSpeedKph >= 0.8) ? drivingSpeedKph : 0;
  const spNorm = spNow > 0 ? Math.min(1, Math.max(0, (spNow - 0.8) / 14.0)) : 0;
  const wxScale = (currentWeatherKind === 'rain' || currentWeatherKind === 'snow') ? 0.72 : 1.0;
  const tgtRefl = skyBlend * dEase * spNorm * wxScale;
  drvReflAmt += (tgtRefl - drvReflAmt) * Math.min(1, dt * 3.2);
  if (Math.abs(tgtRefl - drvReflAmt) < 0.003) drvReflAmt = tgtRefl;
  // 纯行驶距离累计（不乘随场景改变的频率系数），彻底消除切换时段时的快速闪过跳变
  if (spNow > 0) drvReflPhase += (spNow / 3.6) * dt * 0.48;
  else if (drvReflAmt < 0.002 && Math.abs(drvReflPhase) > 680) drvReflPhase %= 68.0;
  if (window.__p7CarSnowU) {
    window.__p7CarSnowU.uCarSnow.value = skyBlend * sEase * (1.0 - 0.25 * dEase);
    if (window.__p7CarSnowU.uDrvPhase) window.__p7CarSnowU.uDrvPhase.value = drvReflPhase;
    if (window.__p7CarSnowU.uDrvAmt) window.__p7CarSnowU.uDrvAmt.value = drvReflAmt;
  }
  if (skyDomeMesh) {
    const showSky = skyBlend > 0.005;
    skyDomeMesh.visible = showSky;
    if (showSky) {
      skyDomeMesh.material.opacity = skyBlend * skyMix;
      if (camera) skyDomeMesh.position.copy(camera.position);
      if (window.__p7SkyMesh) {
        skyDomeMesh.rotation.y = window.__p7SkyMesh.rotation.y;
        window.__p7SkyMesh.visible = false;
      }
    }
    if (skyDomePrevMesh) {
      const showPrev = showSky && skyTransT < 1;
      skyDomePrevMesh.visible = showPrev;
      if (showPrev) {
        skyDomePrevMesh.material.opacity = skyBlend;
        if (camera) skyDomePrevMesh.position.copy(camera.position);
        skyDomePrevMesh.rotation.y = skyDomeMesh.rotation.y;
      }
    }
  }
  if (groundMesh && groundUniforms) {
    const gOp = skyBlend * (1.0 - dEase);
    groundMesh.visible = gOp > 0.005;
    groundUniforms.uOpacity.value = gOp;
  }
  if (driveFloorMesh && driveFloorUniforms) {
    const fOp = skyBlend * dEase;
    driveFloorMesh.visible = fOp > 0.005;
    driveFloorUniforms.uOpacity.value = fOp;
  }
  if (contactShadowMesh) {
    contactShadowMesh.visible = skyBlend > 0.005;
    contactShadowMesh.material.opacity = skyBlend * (1.0 - 0.16 * dEase);
  }
  const showCharge = chargeBlend > 0.005;
  if (chargeBackdropMesh) chargeBackdropMesh.visible = showCharge;
  if (chargeFloorMesh) chargeFloorMesh.visible = showCharge;
  if (chargeSweepLight) chargeSweepLight.visible = showCharge;
  if (chargeSweepTopLight) { chargeSweepTopLight.visible = showCharge; chargeSweepTopLight.intensity = 0.02 * chargeBlend; }
  if (chargeBackdropUniforms && showCharge) {
    chargeWaveClock += dt;
    // 10.0s calm, serene sweep completely off-screen left (+16.5) -> off-screen right (-16.5), followed by a 1.0s pause
    const sweepDur = 10.0;
    const pauseDur = 1.0;
    const t = chargeWaveClock % (sweepDur + pauseDur);
    if (t < sweepDur) {
      const p = t / sweepDur;
      const sweepZ = 16.5 - p * 33.0;
      const amp = smooth(0.0, 0.12, p) * (1.0 - smooth(0.88, 1.0, p));
      chargeBackdropUniforms.uSweepZ.value = sweepZ;
      chargeBackdropUniforms.uSweepAmp.value = amp;
      chargeBackdropUniforms.uFade.value = chargeBlend;
      if (chargeSweepLight) {
        const overCar = Math.exp(-(sweepZ * sweepZ) / 12.0);
        chargeSweepLight.position.set(0.15, 2.55, Math.max(-4.5, Math.min(4.5, sweepZ)));
        chargeSweepLight.intensity = 4.2 * overCar * amp * chargeBlend;
      }
    } else {
      // 1-second pause after green light has completely exited the right edge
      chargeBackdropUniforms.uSweepZ.value = 16.5;
      chargeBackdropUniforms.uSweepAmp.value = 0.0;
      chargeBackdropUniforms.uFade.value = chargeBlend;
      if (chargeSweepLight) chargeSweepLight.intensity = 0;
    }
  }
  if (window.__P7CarPlate && typeof window.__P7CarPlate.setBrightness === 'function') {
    const skyPlate = (horizonMode === 'sky' && currentHorizonKey === 'night') ? 0.38 : 1.0;
    const tgtPlate = skyPlate * (1 - chargeBlend) + 0.18 * chargeBlend;
    plateBright += (tgtPlate - plateBright) * Math.min(1, dt * 3.2);
    if (Math.abs(tgtPlate - plateBright) < 0.004) plateBright = tgtPlate;
    window.__P7CarPlate.setBrightness(plateBright);
  }
}

function addContactShadow(scene, box) {
  // 纯像素级 SDF 柔边环境光遮蔽阴影：不依赖 ctx.roundRect / ctx.filter（兼容老版本车机 Android WebView）
  const W = 256, H = 512;
  const canvas = document.createElement('canvas');
  canvas.width = W; canvas.height = H;
  const ctx = canvas.getContext('2d');
  const img = ctx.createImageData(W, H);
  const d = img.data;

  // 归一化坐标系 u,v ∈ [-1, 1]（车宽沿 u，车长沿 v）
  function sdRoundRect(px, py, bx, by, r) {
    const qx = Math.abs(px) - bx + r;
    const qy = Math.abs(py) - by + r;
    const ox = Math.max(qx, 0), oy = Math.max(qy, 0);
    return Math.hypot(ox, oy) + Math.min(Math.max(qx, qy), 0) - r;
  }

  const wheels = [
    [-0.32, -0.30], [0.32, -0.30],
    [-0.32,  0.30], [0.32,  0.30]
  ];

  for (let y = 0; y < H; y++) {
    const v = ((y + 0.5) / H) * 2 - 1;
    for (let x = 0; x < W; x++) {
      const u = ((x + 0.5) / W) * 2 - 1;
      // 1) 车身主底盘柔和 SDF（外围柔光晕 + 中层底盘影 + 核心深度）
      const sdBody = sdRoundRect(u, v, 0.36, 0.49, 0.22);
      const sdCore = sdRoundRect(u, v, 0.28, 0.41, 0.18);
      const outer = Math.exp(-Math.pow(Math.max(0, sdBody + 0.04) / 0.26, 2)) * 0.26;
      const mid   = Math.exp(-Math.pow(Math.max(0, sdBody + 0.02) / 0.13, 2)) * 0.38;
      const core  = Math.exp(-Math.pow(Math.max(0, sdCore)        / 0.09, 2)) * 0.36;

      // 2) 四轮触地柔影（宽柔高斯，自然融进车身底影，不突兀）
      let wheelAO = 0;
      for (let wi = 0; wi < 4; wi++) {
        const du = (u - wheels[wi][0]) / 0.13;
        const dv = (v - wheels[wi][1]) / 0.11;
        wheelAO += Math.exp(-(du * du + dv * dv)) * 0.22;
      }

      // 3) 边缘径向渐隐，确保阴影平面边界完全不可见
      const edgeR = Math.hypot(u, v);
      const fade = 1 - smooth(0.58, 0.98, edgeR);
      const alpha = Math.min(0.82, (outer + mid + core + wheelAO)) * fade;

      const idx = (y * W + x) * 4;
      d[idx]     = 2;
      d[idx + 1] = 4;
      d[idx + 2] = 8;
      d[idx + 3] = Math.round(alpha * 255);
    }
  }
  ctx.putImageData(img, 0, 0);

  const size = box.getSize(new THREE.Vector3());
  const tex = new THREE.CanvasTexture(canvas);
  tex.minFilter = THREE.LinearFilter;
  tex.magFilter = THREE.LinearFilter;
  tex.needsUpdate = true;
  const mat = new THREE.MeshBasicMaterial({ map: tex, transparent: true, depthWrite: false });
  const plane = new THREE.Mesh(new THREE.PlaneGeometry(size.x * 2.45, size.z * 1.92), mat);
  box.getCenter(plane.position); plane.position.y = -0.004;
  plane.rotation.x = -Math.PI / 2; plane.renderOrder = -10;
  contactShadowMesh = plane;
  scene.add(plane);
}
