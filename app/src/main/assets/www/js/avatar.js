/**
 * 全息形象渲染层 v5：立绘 + 程序化口型。
 *
 * 图片来自美术（assets/www/avatar/cat.png），代码负责：
 * 1. 按 800×1280 竖屏重新构图（原图 3:4，柜子 5:8，必须上下留黑而不是拉伸）
 * 2. 呼吸、轻微摇摆、光晕脉动 —— 让静态图"活"起来
 * 3. 口型：在嘴的位置叠一个随音量张开的"口腔 + 舌头"，音量归零时完全不可见
 * 4. 全息质感：横向扫描条纹 + 边缘辉光
 *
 * 换形象只需替换 avatar/cat.png，并微调 MOUTH 常量（嘴的位置）。
 */
(function (global) {
  'use strict';

  var TAU = Math.PI * 2;

  // 嘴在图中的相对位置（0~1），换图后需要重新标定
  var MOUTH = {
    enabled: false, // 毛球自带微笑，不做口型
    x: 0.500,     // 0.5 = 画面水平居中
    y: 0.478,     // 嘴线所在的高度比例（张嘴从这里向下展开）
    w: 0.070,     // 张嘴最大宽度（相对图宽）
    h: 0.052      // 张嘴最大高度（相对图宽）
  };

  // 眼睛位置（相对原图：x 按宽度比例，y 按高度比例）
  var EYES = [
    { x: 0.386, y: 0.458, rx: 0.058, ry: 0.042 },
    { x: 0.629, y: 0.459, rx: 0.058, ry: 0.042 }
  ];

  function AvatarStage(canvas) {
    this.canvas = canvas;
    this.ctx = canvas.getContext('2d');

    this.W = 0;
    this.H = 0;
    this.dpr = 1;

    this.level = 0;
    this.mouth = 0;
    this.state = 'idle';

    // 眨眼
    this.blink = 0;              // 0 = 睁眼，1 = 闭眼
    this.blinkStart = -1;
    this.nextBlink = 2200 + Math.random() * 2500;

    // 视线跟随：人脸横向位置 0~1，0.5 为正前方
    this.gaze = 0.5;
    this.gazeCur = 0.5;

    // 调试用：?blink=0.5 可把眼睑固定在半闭状态
    this.forceBlink = -1;
    var bm = /blink=([0-9.]+)/.exec(location.search);
    var gm = /gaze=([0-9.]+)/.exec(location.search);
    if (gm) { this.gaze = parseFloat(gm[1]); this.gazeCur = this.gaze; }
    if (bm) this.forceBlink = Math.min(1, parseFloat(bm[1]));

    this.img = null;
    this.imgReady = false;

    this.t0 = performance.now();
    this.lastFrame = 0;
    this.raf = null;
    this.cache = {};

    this._loop = this._loop.bind(this);
    this.resize = this.resize.bind(this);
    global.addEventListener('resize', this.resize);
    this.resize();

    this._loadImage();
  }

  AvatarStage.prototype._loadImage = function () {
    var im = new Image();
    im.onload = function () {
      this.img = im;
      this.imgReady = true;
      this._buildCache();          // 图片尺寸拿到后重算布局
    }.bind(this);
    im.onerror = function () {
      // 图没加载出来时保持黑屏，避免闪一下报错
      this.imgReady = false;
    }.bind(this);
    im.src = 'cat.png';
  };

  AvatarStage.prototype.resize = function () {
    var rect = this.canvas.getBoundingClientRect();
    this.dpr = Math.min(global.devicePixelRatio || 1, 2);
    this.W = Math.max(1, Math.round(rect.width));
    this.H = Math.max(1, Math.round(rect.height));

    this.canvas.width = Math.round(this.W * this.dpr);
    this.canvas.height = Math.round(this.H * this.dpr);

    this.ctx.setTransform(this.dpr, 0, 0, this.dpr, 0, 0);
    this._buildCache();
  };

  AvatarStage.prototype._buildCache = function () {
    var W = this.W, H = this.H, ctx = this.ctx;

    // 直接用原图的背景：按"铺满屏幕"缩放（cropping 两侧），
    // 避免上下留出黑边把背景切成一块矩形。
    var iw = this.img ? this.img.width : 618;
    var ih = this.img ? this.img.height : 795;
    var scale = Math.max(W / iw, H / ih);
    var dw = iw * scale;
    var dh = ih * scale;

    this.layout = {
      x: (W - dw) / 2,
      y: (H - dh) / 2,
      w: dw,
      h: dh
    };

    this.eyeGlow = ctx.createRadialGradient(W / 2, H * 0.30, 0, W / 2, H * 0.30, W * 0.55);
    this.eyeGlow.addColorStop(0, 'rgba(255, 180, 90, 0.10)');
    this.eyeGlow.addColorStop(1, 'rgba(255, 180, 90, 0)');
  };

  AvatarStage.prototype.setLevel = function (v) {
    this.level = Math.max(0, Math.min(1, v || 0));
  };

  AvatarStage.prototype.setState = function (s) {
    this.state = s || 'idle';
  };

  /** 原生传来的人脸横向位置（0~1） */
  AvatarStage.prototype.setGaze = function (x) {
    if (typeof x !== 'number' || isNaN(x)) return;
    this.gaze = Math.max(0, Math.min(1, x));
  };

  AvatarStage.prototype.start = function () {
    if (this.raf) return;
    this.raf = requestAnimationFrame(this._loop);
  };

  AvatarStage.prototype.stop = function () {
    if (this.raf) cancelAnimationFrame(this.raf);
    this.raf = null;
  };

  AvatarStage.prototype._loop = function (now) {
    this.raf = requestAnimationFrame(this._loop);
    if (now - this.lastFrame < 33) return;      // 锁 30fps
    this.lastFrame = now;
    this._update(now);
    this._draw(now);
  };

  AvatarStage.prototype._update = function (now) {
    // 张嘴快、闭嘴慢，避免抽搐
    var k = this.level > this.mouth ? 0.45 : 0.18;
    this.mouth += (this.level - this.mouth) * k;
    if (this.mouth < 0.005) this.mouth = 0;

    // 视线跟随：平滑靠近目标位置，慢一点才像"转头看"
    this.gazeCur += (this.gaze - this.gazeCur) * 0.10;
    if (Math.abs(this.gaze - this.gazeCur) < 0.001) this.gazeCur = this.gaze;

    // 眨眼：每 2~6 秒一次，单次 140ms，用正弦做"合上再睁开"
    if (this.forceBlink >= 0) {
      this.blink = this.forceBlink;
      return;
    }
    if (this.blinkStart < 0 && now > this.nextBlink) {
      this.blinkStart = now;
    }
    if (this.blinkStart >= 0) {
      var p = (now - this.blinkStart) / 140;
      if (p >= 1) {
        this.blinkStart = -1;
        this.blink = 0;
        this.nextBlink = now + 2200 + Math.random() * 3600;
      } else {
        this.blink = Math.sin(p * Math.PI);
      }
    }
  };

  AvatarStage.prototype._draw = function (now) {
    var ctx = this.ctx, W = this.W, H = this.H;
    var t = (now - this.t0) / 1000;

    ctx.clearRect(0, 0, W, H);
    ctx.fillStyle = '#000';
    ctx.fillRect(0, 0, W, H);

    if (!this.imgReady || !this.img) return;

    var L = this.layout;
    // 呼吸：说话时频率加快、幅度加大，静音时缓慢起伏。
    // 毛球没有口型，这是它"正在说话"的唯一动态提示（幅度刻意做得很小）
    var period = 4.6 - this.mouth * 1.4;                     // 秒
    var amp = H * (0.0018 + this.mouth * 0.0032);
    var breathe = Math.sin(t * (TAU / Math.max(2.2, period))) * amp;
    var sway = Math.sin(t * (TAU / 8.4)) * (W * 0.0009);

    // 视线跟随的位移：人往左，它就往左偏一点点（最多约 1.2% 屏宽）
    var gazeShift = (this.gazeCur - 0.5) * 2 * (W * 0.012);

    ctx.save();
    ctx.translate(sway + gazeShift, breathe);

    // 身后柔光，让主体从黑底里"浮"出来
    ctx.fillStyle = this.eyeGlow;
    ctx.fillRect(0, 0, W, H);

    // 主体
    ctx.drawImage(this.img, L.x, L.y, L.w, L.h);

    // 眨眼（眼睑从上往下合）
    this._drawEyelids(ctx, L);

    // 口型
    this._drawMouth(ctx, L);

    ctx.restore();
  };

  /** 眨眼：用毛色把眼睛盖住，并在下缘画一条眼睑线 */
  AvatarStage.prototype._drawEyelids = function (ctx, L) {
    if (this.blink <= 0.02) return;

    for (var i = 0; i < EYES.length; i++) {
      var e = EYES[i];
      var cx = L.x + L.w * e.x;
      var cy = L.y + L.h * e.y;
      var rx = L.w * e.rx;
      var ry = L.h * e.ry;
      var top = cy - ry;
      var hh = 2 * ry * this.blink;

      ctx.save();
      ctx.beginPath();
      ctx.ellipse(cx, cy, rx, ry, 0, 0, TAU);
      ctx.clip();

      var dbg = location.search.indexOf('lidbg') >= 0;
      var g = ctx.createLinearGradient(0, top, 0, top + hh);
      g.addColorStop(0, 'rgb(251, 220, 214)');
      g.addColorStop(0.7, 'rgb(247, 197, 194)');
      g.addColorStop(1, 'rgb(241, 180, 180)');
      ctx.fillStyle = dbg ? 'rgba(255,0,255,0.30)' : g;
      ctx.fillRect(cx - rx - 2, top - 2, rx * 2 + 4, hh + 2);
      if (dbg) { ctx.strokeStyle='#00ffff'; ctx.lineWidth=2; ctx.beginPath(); ctx.ellipse(cx, cy, rx, ry, 0, 0, TAU); ctx.stroke(); }

      // 下缘：一条微微下弯的眼睑线
      ctx.strokeStyle = 'rgba(211, 148, 158, 0.9)';
      ctx.lineWidth = Math.max(1.4, L.w * 0.0035);
      ctx.beginPath();
      ctx.moveTo(cx - rx, top + hh);
      ctx.quadraticCurveTo(cx, top + hh + ry * 0.30, cx + rx, top + hh);
      ctx.stroke();

      ctx.restore();
    }
  };

  AvatarStage.prototype._drawMouth = function (ctx, L) {
    if (!MOUTH.enabled) return;     // 毛球：一直微笑，不做口型
    var cx = L.x + L.w * MOUTH.x;
    var lipY = L.y + L.h * MOUTH.y;

    // 原图的 ω 笑嘴已经从素材里抹掉了，改由代码画：
    // 闭嘴时画笑嘴，张嘴时笑嘴一边缩小一边被口腔盖住，过渡才自然
    var sm = Math.max(0, 1 - this.mouth * 3);
    if (sm > 0.02) {
      var sw = L.w * 0.055 * sm;     // 笑嘴半宽（随张口而缩小）
      var dip = L.w * 0.016 * sm;    // 嘴角下垂量
      ctx.save();
      ctx.globalAlpha = sm;
      ctx.strokeStyle = 'rgba(112, 64, 42, 0.92)';
      ctx.lineWidth = Math.max(1.6, L.w * 0.0042);
      ctx.lineCap = 'round';
      ctx.beginPath();
      ctx.moveTo(cx - sw, lipY);
      ctx.quadraticCurveTo(cx - sw * 0.45, lipY + dip, cx, lipY + dip * 0.22);
      ctx.quadraticCurveTo(cx + sw * 0.45, lipY + dip, cx + sw, lipY);
      ctx.stroke();
      ctx.restore();
    }

    if (this.mouth <= 0.02) return;

    // 口腔：胶囊形。宽度随张口量小幅变化，避免小声时变成一条又长又扁的黑杠
    var halfW = L.w * MOUTH.w * (0.45 + 0.55 * this.mouth);
    var top = lipY - L.w * 0.008;
    var bottom = Math.max(
      lipY + L.w * 0.009,
      lipY + L.w * MOUTH.h * this.mouth * 1.6
    );
    var r = Math.min((bottom - top) / 2, halfW * 0.85);

    ctx.save();
    roundRectPath(ctx, cx - halfW, top, halfW * 2, bottom - top, r);
    ctx.fillStyle = '#4E1F16';
    ctx.fill();
    ctx.strokeStyle = 'rgba(120, 52, 30, 0.6)';
    ctx.lineWidth = Math.max(1.2, L.w * 0.003);
    ctx.stroke();
    ctx.restore();

    // 舌头：张口够大时才露，且只占中间一小块，不要拉成一条横线
    if (this.mouth > 0.18) {
      ctx.save();
      roundRectPath(ctx, cx - halfW, top, halfW * 2, bottom - top, r);
      ctx.clip();
      var tw = halfW * 0.50;
      var th = (bottom - top) * 0.40;
      ctx.beginPath();
      ctx.ellipse(cx, bottom - th * 0.30, tw, th, 0, 0, TAU);
      ctx.fillStyle = '#F08F92';
      ctx.fill();
      ctx.restore();
    }
  };

  /** 圆角矩形路径（胶囊形） */
  function roundRectPath(ctx, x, y, w, h, r) {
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

  AvatarStage.prototype._drawScanlines = function (ctx, L) {
    ctx.save();
    ctx.beginPath();
    ctx.rect(L.x, L.y, L.w, L.h);
    ctx.clip();
    ctx.globalCompositeOperation = 'lighter';
    ctx.fillStyle = 'rgba(255, 210, 150, 0.035)';
    for (var y = L.y; y < L.y + L.h; y += 4) {
      ctx.fillRect(L.x, y, L.w, 1);
    }
    ctx.restore();
  };

  global.AvatarStage = AvatarStage;
})(window);
