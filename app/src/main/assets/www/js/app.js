/**
 * 界面逻辑：配置、状态机、字幕、与原生桥接。
 *
 * 原生 → 页面：window.Holo.onEvent(json) / window.Holo.onLevel(v)
 * 页面 → 原生：window.HoloBridge.*
 */
(function () {
  'use strict';

  var bridge = window.HoloBridge || null;

  var el = {
    status: document.getElementById('status'),
    statusText: document.getElementById('statusText'),
    caption: document.getElementById('caption'),
    hint: document.getElementById('hint'),
    sheet: document.getElementById('settings'),
    workspace: document.getElementById('f-workspace'),
    key: document.getElementById('f-key'),
    region: document.getElementById('f-region'),
    voice: document.getElementById('f-voice'),
    instructions: document.getElementById('f-instructions'),
    save: document.getElementById('btn-save'),
    cancel: document.getElementById('btn-cancel'),
    tags: document.getElementById('tags'),
    gear: document.getElementById('btn-settings'),
    askHint: document.getElementById('ask-hint'),
    askText: document.getElementById('ask-text')
  };

  // 背景上的功能标签：左边两个、右边两个，文案与配色都在这里改
  var TAG_LEFT = [
    ['c1', '陪您聊天'],
    ['c2', '听您说话']
  ];
  var TAG_RIGHT = [
    ['c3', '聊聊家常'],
    ['c4', '提醒喝水']
  ];

  (function renderTags() {
    if (!el.tags) return;
    var build = function (list) {
      return list.map(function (t) {
        return '<span class="tag"><i class="' + t[0] + '"></i>' + t[1] + '</span>';
      }).join('');
    };
    el.tags.innerHTML =
      '<div class="tag-col left">' + build(TAG_LEFT) + '</div>' +
      '<div class="tag-col right">' + build(TAG_RIGHT) + '</div>';
  })();

  var stage, activeAsset;
  var avatarField = document.getElementById('f-avatar');
  function mountAvatar(asset) {
    var doctor = asset !== 'cat.png' && typeof window.createDoctor === 'function';
    var next = doctor ? 'a1' : 'cat.png';
    if (stage && next === activeAsset) return;
    var canvas = document.getElementById('stage');
    if (stage) {
      stage.stop();
      if (stage.resize) window.removeEventListener('resize', stage.resize);
      var fresh = canvas.cloneNode(false);
      canvas.parentNode.replaceChild(fresh, canvas);
      canvas = fresh;
    }
    activeAsset = next;
    document.body.classList.toggle('doctor',doctor);
    document.body.classList.toggle('light',!doctor);
    try {
      var instance = doctor ? window.createDoctor(canvas) : new AvatarStage(canvas);
      stage = instance;
      stage.setState(state);
      var ready = stage.start();
      if (doctor) ready.catch(function(err){
        if(stage===instance) {console.warn(err); mountAvatar('cat.png');}
      });
    } catch(err) {
      if (!doctor) throw err;
      console.warn(err);
      mountAvatar('cat.png');
    }
    syncAskHint();
  }

  var state = 'idle';
  var aiText = '';
  var userText = '';
  var clearTimer = null;

  // ------------------------------------------------------------ 底部推荐问题

  var ASK_INTERVAL = 30000;
  var askPool = (Array.isArray(window.HOLO_QUESTIONS) ? window.HOLO_QUESTIONS : [])
    .map(function (q) { return String(q || '').trim(); })
    .filter(function (q) { return q.length > 0; });
  var askBag = [];
  var askLast = '';
  var askReady = false;
  var askTimer = null;
  var askRemaining = ASK_INTERVAL;
  var askStarted = 0;
  var askSwapping = false;
  var askSide = 'left';

  function refillAskBag() {
    askBag = askPool.slice();
    for (var i = askBag.length - 1; i > 0; i--) {
      var j = Math.floor(Math.random() * (i + 1));
      var t = askBag[i];
      askBag[i] = askBag[j];
      askBag[j] = t;
    }
    // 新的一轮不要把上一轮最后一条排在最前
    if (askBag.length > 1 && askBag[0] === askLast) {
      var k = 1 + Math.floor(Math.random() * (askBag.length - 1));
      var tmp = askBag[0];
      askBag[0] = askBag[k];
      askBag[k] = tmp;
    }
  }

  function showNextQuestion() {
    if (!askPool.length) return;
    if (!askBag.length) refillAskBag();
    var q = askBag.shift();
    askLast = q;
    el.askHint.classList.toggle('side-left', askSide === 'left');
    el.askHint.classList.toggle('side-right', askSide === 'right');
    askSide = askSide === 'left' ? 'right' : 'left';
    el.askText.textContent = q;
  }

  function askVisible() {
    if (!askReady || !el.askHint) return false;
    // 本轮需求只改小医；毛球不显示推荐问题。
    if (activeAsset !== 'a1') return false;
    if (el.sheet && !el.sheet.classList.contains('hidden')) return false;
    if (el.caption && el.caption.classList.contains('show')) return false;
    return state === 'sleep' || state === 'idle' || state === 'listening' || state === 'connecting';
  }

  function syncAskHint() {
    if (!askReady || !el.askHint) return;
    if (askSwapping) return;

    var visible = askVisible();
    if (visible) {
      el.askHint.classList.add('show');
      if (!askTimer) {
        if (askRemaining <= 0) askRemaining = ASK_INTERVAL;
        askStarted = Date.now();
        askTimer = setTimeout(onAskTick, askRemaining);
      }
    } else {
      el.askHint.classList.remove('show');
      if (askTimer) {
        clearTimeout(askTimer);
        askTimer = null;
        askRemaining = Math.max(0, askRemaining - (Date.now() - askStarted));
      }
    }
  }

  function onAskTick() {
    askTimer = null;
    askRemaining = ASK_INTERVAL;
    askSwapping = true;
    el.askHint.classList.remove('show');
    setTimeout(function () {
      askSwapping = false;
      showNextQuestion();
      syncAskHint();
    }, 260);
  }

  function initAskHint() {
    if (!el.askHint || !el.askText || !askPool.length) return;
    askReady = true;
    showNextQuestion();
    syncAskHint();
  }

  // ------------------------------------------------------------ 状态

  var STATE_TEXT = {
    idle: '待机',
    sleep: '休眠中',
    connecting: '连接中',
    reconnecting: '重连中',
    listening: '聆听中',
    thinking: '思考中',
    speaking: '说话中',
    error: '出错了'
  };

  var STATE_HINT = {
    sleep: '点击小医，或离开后重新靠近',
    idle: '说句话，试着和我聊聊'
  };

  function setState(s) {
    if (s === 'sleep' || s === 'connecting') {
      clearTimeout(clearTimer);
      aiText = userText = '';
      renderCaption();
    }
    state = s;
    stage.setState(s);

    el.status.className = 'status ' + s;
    el.statusText.textContent = STATE_TEXT[s] || s;

    var hint = STATE_HINT[s];
    if (hint) {
      el.hint.textContent = s==='sleep' && activeAsset==='cat.png' ? '点击毛球，或离开后重新靠近' : hint;
      el.hint.classList.add('show');
    } else {
      el.hint.classList.remove('show');
    }

    // 说话时把标签压暗一点，避免和字幕抢注意力
    if (el.tags) {
      el.tags.classList.toggle('dim', s === 'speaking' || s === 'thinking');
    }

    syncAskHint();
  }

  // ------------------------------------------------------------ 字幕

  function renderCaption() {
    var text = aiText || userText;
    if (!text) {
      el.caption.classList.remove('show');
      el.caption.innerHTML = '';
      syncAskHint();
      return;
    }

    var html = '';
    if (aiText && userText) {
      html += '<span class="user">' + escapeHtml(userText) + '</span>';
    }
    html += escapeHtml(text);
    el.caption.innerHTML = html;
    el.caption.classList.add('show');
    el.caption.scrollTop = el.caption.scrollHeight;
    syncAskHint();
  }

  function escapeHtml(s) {
    return String(s)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;');
  }

  function scheduleClear(ms) {
    if (clearTimer) clearTimeout(clearTimer);
    clearTimer = setTimeout(function () {
      aiText = '';
      userText = '';
      renderCaption();
    }, ms);
  }

  // ------------------------------------------------------------ 配置

  var choice=document.getElementById('sample-voice');
  var play=document.getElementById('sample-play');
  var notice=document.getElementById('sample-status');
  var sampleId=0, sampling=false;
  function candidate(){ return choice.value || el.voice.value.trim(); }
  function resetSample(message) {
    sampleId++;
    if (sampling && bridge && bridge.stopVoicePreview) bridge.stopVoicePreview(false);
    sampling=false;
    play.textContent='试听';
    notice.textContent=message;
  }
  choice.addEventListener('change',function(){
    resetSample('试听将暂停对话并使用百炼额度。选用后请保存。');
  });
  play.addEventListener('click',function(){
    if(sampling){ resetSample('已停止试听'); return; }
    var cfg=currentConfig();
    cfg.voice=candidate();
    if(!bridge || !bridge.previewVoice){ notice.textContent='请在全息仓新版应用中试听'; return; }
    if(!cfg.apiKey || !cfg.workspaceId || !cfg.voice){ notice.textContent='请先填写工作空间、密钥和音色'; return; }
    sampling=true;
    play.textContent='停止试听';
    notice.textContent='正在连接 · '+cfg.voice;
    try { bridge.previewVoice(JSON.stringify(cfg),++sampleId); }
    catch(e){ resetSample('无法开始试听，请重试'); }
  });
  document.getElementById('sample-use').addEventListener('click',function(){
    if(!candidate())return;
    el.voice.value=candidate();
    resetSample('已选 '+el.voice.value+'，点击“保存并开始”后生效');
  });

  var networkStatus=document.getElementById('network-status');
  function showNetwork(label, online) {
    networkStatus.textContent=label;
    networkStatus.classList.toggle('online',!!online);
  }
  function openWifi(full) {
    if(!bridge || !bridge.openWifi){showNetwork('请在全息仓新版应用中联网');return;}
    if(sampling)resetSample('已停止试听');
    try { bridge.openWifi(full); }
    catch(e){ showNetwork('无法打开系统网络面板'); }
  }
  document.getElementById('wifi-connect').addEventListener('click',function(){openWifi(false);});
  document.getElementById('wifi-settings').addEventListener('click',function(){openWifi(true);});

  function openSettings(prefill) {
    // 面板已经打开时不要重置输入，否则用户正在输入的内容会被清空
    if (!el.sheet.classList.contains('hidden')) return;

    var cfg = prefill || {};
    avatarField.value = cfg.avatarAsset === 'cat.png' ? 'cat.png' : 'a1';
    el.workspace.value = cfg.workspaceId || '';
    el.key.value = cfg.apiKey || '';
    el.region.value = cfg.region || 'cn-beijing';
    document.getElementById('f-city').value = cfg.city || '济南';
    el.voice.value = cfg.voice || 'Andre';
    choice.value=el.voice.value;
    if(choice.selectedIndex===-1)choice.value='';
    resetSample('试听将暂停对话并使用百炼额度。选用后请保存。');
    el.instructions.value = cfg.instructions || '';
    showTip('提示：长按屏幕 5 秒可重新打开此面板。Key 仅保存在本机，请勿在公共设备上使用长期 Key。', false);
    el.sheet.classList.remove('hidden');
    syncAskHint();
    var inner=el.sheet.querySelector('.sheet-inner');
    if(inner)inner.scrollTop=0;
    if(bridge && bridge.networkStatus)bridge.networkStatus();
    else showNetwork('请在全息仓新版应用中联网');
  }

  /** 面板底部的提示区，同时用来显示校验错误（WebView 里 alert 不显示） */
  function showTip(text, isError) {
    var tip = el.sheet.querySelector('.tip:last-child');
    if (!tip) return;
    tip.textContent = text;
    tip.style.color = isError ? '#ff9a9a' : '';
  }

  function closeSettings() {
    resetSample('');
    el.sheet.classList.add('hidden');
    syncAskHint();
  }

  function currentConfig() {
    return {
      city: document.getElementById('f-city').value.trim() || '济南',
      profileVersion: 24,
      avatarAsset: avatarField.value,
      workspaceId: el.workspace.value.trim(),
      apiKey: el.key.value.trim(),
      region: el.region.value,
      voice: el.voice.value.trim() || 'Andre',
      instructions: el.instructions.value.trim(),
      model: 'qwen3.8-omni-flash-realtime'
    };
  }

  el.save.addEventListener('click', function () {
    var cfg = currentConfig();

    if (!cfg.workspaceId) {
      showTip('请填写 Workspace ID：百炼控制台 → 业务空间 → 复制 ws- 开头那一串', true);
      return;
    }
    if (!cfg.apiKey) {
      showTip('请填写 API Key：百炼控制台右上角 → API-KEY，sk- 开头', true);
      return;
    }

    if (bridge) {
      var ok = false;
      try {
        ok = bridge.saveConfig(JSON.stringify(cfg));
      } catch (e) {
        ok = false;
      }
      if (!ok) {
        showTip('保存失败，请重试', true);
        return;
      }
      loadedConfig = cfg;
      Weather.start(cfg.city);
      mountAvatar(cfg.avatarAsset);
      closeSettings();
      setState('connecting');
      bridge.start();
    } else {
      showTip('未检测到原生接口，无法启动', true);
    }
  });

  el.cancel.addEventListener('click', function () {
    closeSettings();
    if(bridge && bridge.stopVoicePreview)bridge.stopVoicePreview(true);
    // 没配置好就关掉面板的，1 分钟内不要再自动弹出打断用户
    if (!loadedConfig || !loadedConfig.apiKey) {
      suppressUntil = Date.now() + 60000;
    }
  });

  // 右上角齿轮：直接打开配置面板
  if (el.gear) {
    el.gear.addEventListener('click', function (e) {
      e.stopPropagation();
      openSettings(loadedConfig);
    });
  }

  // 长按 5 秒打开配置
  // The avatar canvas is replaced when switching characters. Delegate taps to the document.
  document.addEventListener('click',function(e){
    if(!e.target || e.target.id!=='stage' || !el.sheet.classList.contains('hidden'))return;
    if(state!=='sleep' && state!=='speaking' && state!=='thinking')return;
    if(bridge && bridge.tapAvatar)bridge.tapAvatar();
  });
  var pressTimer = null;
  document.addEventListener('touchstart', function (e) {
    if (e.target.closest && e.target.closest('.sheet')) return;
    pressTimer = setTimeout(function () {
      openSettings(loadedConfig);
    }, 5000);
  }, { passive: true });

  ['touchend', 'touchmove', 'touchcancel'].forEach(function (evt) {
    document.addEventListener(evt, function () {
      if (pressTimer) clearTimeout(pressTimer);
      pressTimer = null;
    }, { passive: true });
  });

  // ------------------------------------------------------------ 与原生通信

  var loadedConfig = null;
  var suppressUntil = 0;    // 用户主动关掉配置面板后的静默期

  window.Holo = {
    onLevel: function (v) {
      stage.setLevel(v);
    },

    // 人脸横向位置（0~1），驱动视线跟随
    onFace: function (x) {
      stage.setGaze(x);
    },

    onEvent: function (json) {
      var msg;
      try {
        msg = typeof json === 'string' ? JSON.parse(json) : json;
      } catch (e) {
        return;
      }

      switch (msg.type) {
        case 'network':
          showNetwork(msg.label,msg.online);
          break;
        case 'sample':
          if(msg.id===sampleId){
            notice.textContent=msg.message;
            if(msg.done){sampling=false;play.textContent='试听';}
          }
          break;
        case 'weather': Weather.update(msg); break;
        case 'interrupted':
          clearTimeout(clearTimer);
          aiText=userText='';
          renderCaption();
          stage.setLevel(0);
          setState('listening');
          break;
        case 'welcome':
          if (stage.greet) stage.greet();
          break;
        case 'state':
          if (msg.state === 'need_config') {
            if (Date.now() > suppressUntil) openSettings(loadedConfig);
            setState('idle');
          } else {
            if (msg.state === 'listening' && state === 'speaking') {
              scheduleClear(4000);
            }
            setState(msg.state);
          }
          break;

        case 'caption':
          clearTimeout(clearTimer);
          if (msg.role === 'user') {
            userText = msg.text;
            aiText = '';
          } else {
            aiText += msg.text;
          }
          renderCaption();
          break;

        case 'error':
          setState('error');
          el.caption.innerHTML = escapeHtml(msg.message || '出错了');
          el.caption.classList.add('show');
          scheduleClear(5000);
          break;
      }
    }
  };

  // ------------------------------------------------------------ 启动

  function boot() {
    if (!bridge) {
      mountAvatar('a1');
      setState('idle');
      el.hint.textContent = '预览模式（未在柜子 App 内运行）';
      el.hint.classList.add('show');
      return;
    }

    var raw = bridge.loadConfig();
    if (raw) {
      try {
        loadedConfig = JSON.parse(raw);
      } catch (e) {
        loadedConfig = null;
      }
    }

    mountAvatar(loadedConfig && loadedConfig.avatarAsset);
    if (loadedConfig && loadedConfig.apiKey && loadedConfig.workspaceId) {
      // 有配置：先休眠，等人走近由原生唤醒（不再自动连接）
      setState('sleep');
    } else {
      openSettings(loadedConfig);
      setState('idle');
    }
  }

  initAskHint();
  boot();
  Weather.start(loadedConfig && loadedConfig.city);

  // 预览用：index.html?demo=1 看"说话中"的样子，?demo=0.3 可指定张口量
  if (!bridge && location.search.indexOf('demo') >= 0) {
    var m = /demo=([0-9.]+)/.exec(location.search);
    var lv = m ? parseFloat(m[1]) : 0.8;
    setState('speaking');
    setInterval(function(){stage.setLevel(lv*Math.abs(Math.sin(performance.now()*.012)));},33);
    aiText = '您好，我是小医，欢迎来聊聊。';
    renderCaption();
  }
})();
