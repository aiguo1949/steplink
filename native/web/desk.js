'use strict';
/**
 * StepLink 电脑端界面逻辑
 * 数据来源：/api/info（本机/房间/局域网地址/外网状态）+ WebSocket 实时消息
 */

(function () {
  var $ = function (s, r) {
    return (r || document).querySelector(s);
  };
  var $$ = function (s, r) {
    return Array.prototype.slice.call((r || document).querySelectorAll(s));
  };
  var LS = {
    get: function (k, d) {
      try {
        var v = localStorage.getItem('steplink.' + k);
        return v === null ? d : v;
      } catch (e) {
        return d;
      }
    },
    set: function (k, v) {
      try {
        localStorage.setItem('steplink.' + k, v);
      } catch (e) {}
    },
  };

  var info = {};
  var state = {
    messages: [],
    unread: {},
    muted: false,
    filter: 'all',
    keyword: '',
    peer: null,
    devices: [],
    online: false,
    view: 'chat',
    tasks: [],
    taskLevel: 'devices',
    ctxTask: null,
    activeDevice: '',
    activeDeviceName: '',
    selfId: '',
    room: '',
    lastTyping: 0,
    curTask: null,
    calEvents: [],
    calYM: '',
    calSel: '',
    threads: {},
    amooLoaded: {},
    amooSeq: {},
    attach: [],
    taskStats: {},
  };

  var link = null;
  window.SL = {
    state: state,
    get link() { return link; },
    // 从任务/图库面板切回来时把列表和聊天区显示出来
    // 打开消息与通知（三页签那套）
    showMsg: function () {
      var mn = document.querySelector('.main');
      if (mn) { mn.classList.remove('im-mode'); mn.classList.remove('set-mode'); mn.classList.add('msg-mode'); }
      if (taskEls.chat) taskEls.chat.hidden = true;
      if (taskEls.panel) taskEls.panel.hidden = true;
      var ph = document.querySelector('#phonePanel');
      if (ph) ph.hidden = true;
      if (els.capsule) els.capsule.classList.add('hidden');
      state.view = 'msg';
    },
    // 打开设置（整块面板）
    showSettings: function () {
      var mn2 = document.querySelector('.main');
      if (mn2) { mn2.classList.remove('msg-mode'); mn2.classList.remove('im-mode'); mn2.classList.add('set-mode'); }
      if (taskEls.chat) taskEls.chat.hidden = true;
      if (taskEls.panel) taskEls.panel.hidden = true;
      var ph2 = document.querySelector('#phonePanel');
      if (ph2) ph2.hidden = true;
      if (els.capsule) els.capsule.classList.add('hidden');
      state.view = 'settings';
    },
    // 打开聊天与传输（左侧列表 + 右侧聊天）
    showIm: function () {
      var mn1 = document.querySelector('.main');
      if (mn1) { mn1.classList.remove('msg-mode'); mn1.classList.remove('set-mode'); mn1.classList.add('im-mode'); }
      if (taskEls.chat) taskEls.chat.hidden = true;
      if (taskEls.panel) taskEls.panel.hidden = true;
      var ph1 = document.querySelector('#phonePanel');
      if (ph1) ph1.hidden = true;
      if (els.capsule) els.capsule.classList.add('hidden');
      state.view = 'im';
    },
    showMain: function () {
      var mn0 = document.querySelector('.main');
      if (mn0) { mn0.classList.remove('msg-mode'); mn0.classList.remove('im-mode'); mn0.classList.remove('set-mode'); }
      var lp = document.querySelector('.list');
      if (lp) lp.hidden = false;
      if (taskEls.panel) taskEls.panel.hidden = true;
      var ph = document.querySelector('#phonePanel');
      if (ph) ph.hidden = true;
      if (taskEls.chat) taskEls.chat.hidden = false;
      if (els.capsule) els.capsule.classList.remove('hidden');
      state.view = 'chat';
    },
  };
  var els = {
    roomChip: $('#roomChip'),
    lanPill: $('#lanPill'),
    lanDot: $('#lanDot'),
    lanText: $('#lanText'),
    wanPill: $('#wanPill'),
    wanDot: $('#wanDot'),
    wanText: $('#wanText'),
    deviceList: $('#deviceList'),
    msgList: $('#msgList'),
    chat: $('#chat'),
    chatTitle: $('#chatTitle'),
    chatSub: $('#chatSub'),
    input: $('#input'),
    sendBtn: $('#sendBtn'),
    capsule: $('#capsule'),
    capsuleList: $('#capsuleList'),
    capsuleBadge: $('#capsuleBadge'),
    statusLeft: $('#statusLeft'),
    statusRight: $('#statusRight'),
    peerName: $('#peerName'),
    lanList: $('#lanList'),
  };

  /* ---------- 工具 ---------- */
  function esc(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }
  function timeStr(ts) {
    var d = new Date(ts);
    var hh = ('0' + d.getHours()).slice(-2);
    var mm = ('0' + d.getMinutes()).slice(-2);
    var today = new Date();
    var sameDay =
      d.getFullYear() === today.getFullYear() &&
      d.getMonth() === today.getMonth() &&
      d.getDate() === today.getDate();
    if (sameDay) return hh + ':' + mm;
    return d.getMonth() + 1 + '-' + ('0' + d.getDate()).slice(-2) + ' ' + hh + ':' + mm;
  }
  function bytes(n) {
    if (n < 1024) return n + ' B';
    if (n < 1048576) return (n / 1024).toFixed(1) + ' KB';
    if (n < 1073741824) return (n / 1048576).toFixed(1) + ' MB';
    return (n / 1073741824).toFixed(2) + ' GB';
  }
  function toast(text) {
    if (typeof text !== 'string') return;
    var t = document.createElement('div');
    t.className = 'toast';
    t.textContent = text;
    $('#toasts').appendChild(t);
    setTimeout(function () {
      t.classList.add('out');
      setTimeout(function () {
        t.remove();
      }, 260);
    }, 1800);
  }

  window.toast = toast;

  /* 顶部状态：只有变化时才写 DOM，避免每次都重绘导致文字来回跳 */
  var pillCache = { lan: '', wan: '' };

  function setPill(which, text, state) {
    // state: ok / warn / off
    var key = text + '|' + state;
    if (pillCache[which] === key) return;
    pillCache[which] = key;
    var pill = which === 'lan' ? els.lanPill : els.wanPill;
    var dot = which === 'lan' ? els.lanDot : els.wanDot;
    var lab = which === 'lan' ? els.lanText : els.wanText;
    if (lab) lab.textContent = text;
    if (dot) dot.className = 'dot ' + (state === 'ok' ? 'on' : state === 'warn' ? 'warn' : 'off');
    if (pill) pill.className = 'pill ' + (state === 'ok' ? 'ok' : state === 'warn' ? 'warn' : 'muted');
  }

  /* ---------- 初始化 ---------- */
  function boot() {
    startAmooPoll();   // 全局轮询：不管从哪个入口打开任务，界面都会自己跟手机同步
    fetch('/api/info')
      .then(function (r) {
        return r.json();
      })
      .then(function (j) {
        info = j;
        state.room = j.room;
        if (els.roomChip) els.roomChip.textContent = j.room;
        applyWan(j);
        $('#verText').textContent = 'v' + j.version + ' · ' + j.mode;
        renderLan();
        connect();
        tickClock();
      })
      .catch(function () {
        toast('读取本机信息失败');
      });
  }

  function renderLan() {
    if (!els.lanList) return;
    var urls = info.mobileUrls && info.mobileUrls.length ? info.mobileUrls : [];
    els.lanList.innerHTML =
      urls
        .map(function (u) {
          return (
            '<div class="lanrow"><span class="lanurl">' +
            esc(u) +
            '</span><button class="mini" data-copy="' +
            esc(u) +
            '">复制</button></div>'
          );
        })
        .join('') || '<div class="lanrow muted">未检测到局域网地址</div>';
  }

  // 界面心跳：窗口一关就不再打，服务端 20 秒后自己退出。
  // 以前是服务端反复调 wmic 查进程，老机器上一卡就是几十秒，进程能赖三分钟。
  (function () {
    var beat = function () {
      try {
        var x = new XMLHttpRequest();
        x.open('GET', '/api/ui/ping?t=' + Date.now(), true);
        x.send(null);
      } catch (e) {}
    };
    beat();
    setInterval(beat, 5000);
  })();

  function connect() {
    link = new StepLink.Link({
      room: state.room,
      role: 'desktop',
      // 用服务端认的那套 id，否则设备表里的「本机」和房间成员对不上，私聊发不过去
      id: (typeof info !== 'undefined' && info && info.selfId) ? info.selfId : '', 
      name: (typeof info !== 'undefined' && info && info.name) ? info.name : LS.get('name', '我的电脑'),
      token: LS.get('token', ''),
    });

    link.on('status', function (s) {
      state.online = s.state === 'online';
      // 外网模式（中转/穿透）下这条链路本来就走公网，标成“内网”会让人误判
      var viaCN = (typeof info !== 'undefined' && info &&
        (info.mode === 'relay' || info.mode === 'bridge')) ? '外网' : '内网';
      if (state.online) {
        setPill('lan', viaCN + '：已连接', 'ok');
      } else if (s.state === 'connecting') {
        setPill('lan', viaCN + '：连接中', 'warn');
      } else {
        setPill('lan', viaCN + '：已断开', 'off');
      }
      renderStatus();
    });

    link.on('welcome', function (w) {
      applyPresence(w.peers || []);
      state.room = w.room;
      els.roomChip.textContent = w.room;
      renderDevices();
      // 历史消息
      (w.history || []).forEach(function (m) {
        addMessage(m, true);
      });
      renderAll();
    });

    link.on('welcome', function () {
      loadTasks();
    });

    // 深链：/##tasks 直接打开任务面板
    if (location.hash === '#tasks') {
      $$('.navitem').forEach(function (x) {
        x.classList.remove('active');
      });
      var tn = document.querySelector('.navitem[data-nav="tasks"]');
      if (tn) tn.classList.add('active');
      showView('tasks');
    } else {
      loadTasks();
      showView('home');
    }

    link.on('presence', function (peers) {
      applyPresence(peers || []);
      renderDevices();
      renderStatus();
    });

    link.on('message', function (m) {
      addMessage(m);
      renderAll();
      notify(m);
    });

    // 谁的任务变了（哪台设备都算），当前正看着它就直接刷新，不用轮询
    link.on('tasks-changed', function (m) {
      var dev = (m && m.device) || '';
      var cur = state.activeDevice || '';
      if (!cur || cur === dev || dev === (link.self && link.self.id)) {
        if (state.view === 'tasks') loadTasks();
      }
    });

    // 手机推来的会话增量：对得上号就直接并进缓存，不用再去问一次
    link.on('tasks', function (m) {
      onTasksPush(m);
    });

    // 传输层 v1：标准结构（正文纯文字 + 附件数组），按 seq 排序、按 id 去重
    link.on('l2', function (m) {
      if (!m || !m.conv) return;
      var conv = m.conv;
      var box = state.link2 || (state.link2 = {});
      var cur = box[conv] || (box[conv] = { seq: 0, msgs: [] });
      (m.msgs || []).forEach(function (x) {
        if (!x) return;
        for (var i = 0; i < cur.msgs.length; i++) {
          if (x.id && cur.msgs[i].id === x.id) return;   // 同一条到两次只留一份
        }
        cur.msgs.push(x);
      });
      cur.msgs.sort(function (a, b) { return (a.seq || 0) - (b.seq || 0); });
      if (cur.msgs.length > 400) cur.msgs = cur.msgs.slice(-400);
      if (m.seq) cur.seq = m.seq;
      if (m.reset) state.link2Reset = conv;

      // 并进线程缓存：表头、气泡、缩略图都靠它渲染
      var id = 'amoo:' + conv;
      var items = (m.msgs || []).map(function (x) {
        return {
          who: x.role === 'user' ? 'me' : 'amoo',
          text: x.text || '',
          src: x.src || '',
          ts: x.ts || 0,
          seq: x.seq || 0,
          id: x.id || '',
          think: x.think || '',
          tools: x.tools || null,
          files: x.files || null,
          state: x.state || '',
          pending: x.state === 'sending'
        };
      });
      if (items.length) mergeThread(id, items);
      // 当前正开着这个会话就重绘
      if (state.curTask === 'amoo:' + conv) {
        var t = findTask(state.curTask);
        if (t) renderTaskDetail(t);
      }
    });

    // 手机推来的会话状态：在不在跑 + 排队清单，直接照它渲染
    link.on('state', function (m) {
      var key = (m && m.key) || '';
      if (!key) return;
      var id = 'amoo:' + key;
      state.phoneState = state.phoneState || {};
      var st = (m && m.state) || {};
      state.phoneState[id] = { running: !!st.running, items: st.items || [] };
      if (state.curTask === id) {
        renderQueue(st.items || [], !!st.running);
        var t = findTask(id);
        if (t) renderTaskDetail(t);
      }
    });

    link.on('file-begin', function (m) {
      addMessage(
        {
          t: 'file',
          id: m.id,
          ts: m.ts,
          from: m.from,
          kind: 'file',
          name: m.name,
          size: m.size,
          chunks: m.chunks,
          mime: m.mime,
          phase: 'begin',
          to: m.to,
          dm: m.dm,
        },
        true
      );
      renderAll();
    });

    link.on('file-progress', function (p) {
      var el = $('[data-fid="' + p.id + '"]');
      if (el) {
        var pct = Math.round((p.got / p.total) * 100);
        $('.fprog', el).style.width = pct + '%';
        $('.fpct', el).textContent = pct + '%';
      }
    });

    link.on('file-done', function (d) {
      var fromId = d.meta && d.meta.from ? d.meta.from.id : '';
      if (fromId && fromId === (link.self && link.self.id)) return;   // 自己发的，不用再收一遍
      var el = $('[data-fid="' + d.meta.id + '"]');
      if (el && el.classList.contains('me')) return;   // 自己发出的那份，不重复处理
      var url = URL.createObjectURL(d.blob);
      if (el) {
        el.classList.add('done');
        $('.fprog', el).style.width = '100%';
        var btn = document.createElement('a');
        btn.className = 'mini primary';
        btn.href = url;
        btn.download = d.meta.name;
        btn.textContent = '保存';
        el.appendChild(btn);
      }
      if (window.IM) window.IM.onFileDone(d);
      saveSide(d.meta.name, d.blob);
      toast('收到文件 ' + d.meta.name);
    });

    link.on('typing', function () {
      els.chatSub.textContent = '正在输入…';
      clearTimeout(state.lastTyping);
      state.lastTyping = setTimeout(function () {
        els.chatSub.textContent = state.peer ? '在线' : '选择左侧会话';
      }, 1600);
    });

    link.connect();
  }

  /* 浏览器里收到的文件顺手存一份 */
  function saveSide(name, blob) {
    try {
      var a = document.createElement('a');
      a.href = URL.createObjectURL(blob);
      a.download = name;
      a.click();
    } catch (e) {}
  }

  /* ---------- 消息 ---------- */
  function addMessage(m, silent) {
    if (m.t !== 'msg' && m.t !== 'file') return;
    // 任务详情里的对话只留在任务面板，聊天区不显示
    if (m.task) {
      if (m.kind === 'agent' || m.body) {
        saveTurn(m.task, { who: (m.from && m.from.id === (link.self && link.self.id)) ? 'me' : 'amoo', text: m.body || '', ok: m.ok !== false, ts: m.ts || Date.now() });
        if (state.curTask === m.task) renderTaskDetail(findTask(m.task));
      }
      return;
    }
    if (state.messages.some(function (x) {
      return x.id === m.id && x.t === m.t;
    }))
      return;
    state.messages.push(m);
    state.messages.sort(function (a, b) {
      return a.ts - b.ts;
    });
    var key = m.from ? m.from.name : '未知';

    if (window.IM) window.IM.onMessage(m);
    if (!silent && m.from && m.from.id !== (link.self && link.self.id)) {
      if (state.peer !== key && !state.muted) state.unread[key] = (state.unread[key] || 0) + 1;
    }
  }

  function peerNames() {
    var set = {};
    state.messages.forEach(function (m) {
      if (m.from && m.from.role !== 'desktop') set[m.from.name] = true;
    });
    (state.devices || []).forEach(function (p) {
      if (p.role !== 'desktop') set[p.name] = true;
    });
    return Object.keys(set);
  }

  function renderDevices() {
    if (window.IM && window.IM.loadDevices) window.IM.loadDevices();
    var html = '';
    (state.devices || []).forEach(function (p) {
      if (p.role === 'desktop') return;
      html +=
        '<div class="dev"><div class="devicon phone">' +
        (p.role === 'bridge' ? '中' : '机') +
        '</div><div class="devinfo"><div class="devname">' +
        esc(p.name) +
        '</div><div class="devmeta"><span class="dot on"></span>' +
        (p.role === 'bridge' ? '外网通道' : '在线 · 已同步') +
        '</div></div></div>';
    });
    if ((state.devices || []).filter(function (p) {
      return p.role !== 'desktop';
    }).length === 0) {
      html += '<div class="dev empty"><div class="devinfo"><div class="devmeta muted">还没有手机连进来</div></div></div>';
    }
    els.deviceList.innerHTML = html;
    if (els.peerName) els.peerName.textContent = LS.get('name', '我的电脑');
  }

  function renderList() {
    if (window.IM && document.querySelector('.main.im-mode')) { window.IM.render(); return; }
    var names = peerNames();
    var kw = state.keyword.toLowerCase();
    var html = '';

    var convs = names.map(function (n) {
      var msgs = state.messages.filter(function (m) {
        return m.from && m.from.name === n;
      });
      var last = msgs[msgs.length - 1];
      return {
        name: n,
        msgs: msgs,
        last: last,
        ts: last ? last.ts : 0,
        unread: state.unread[n] || 0,
      };
    });

    convs.sort(function (a, b) {
      return b.ts - a.ts;
    });
    // Amoo 固定在第一位：手机发来的电脑指令都汇到这里
    var amooMsgs = state.messages.filter(function (m) {
      return m.from && m.from.name === 'Amoo';
    });
    convs = convs.filter(function (c) {
      return c.name !== 'Amoo';
    });
    convs.unshift({
      name: 'Amoo',
      msgs: amooMsgs,
      last: amooMsgs[amooMsgs.length - 1],
      ts: amooMsgs.length ? amooMsgs[amooMsgs.length - 1].ts : 0,
      unread: state.unread['Amoo'] || 0,
    });

    convs.forEach(function (c) {
      if (kw) {
        var hit = c.msgs.some(function (m) {
          return String(m.body || m.name || '').toLowerCase().indexOf(kw) >= 0;
        });
        if (!hit && c.name.toLowerCase().indexOf(kw) < 0) return;
      }
      var preview = c.last
        ? c.last.t === 'file'
          ? '[文件] ' + (c.last.name || '')
          : c.last.kind === 'notice'
            ? '[' + (c.last.app || '通知') + '] ' + textOnly(c.last.body).slice(0, 30)
            : textOnly(c.last.body).slice(0, 40)
        : '暂无消息';
      html +=
        '<div class="row' +
        (state.peer === c.name ? ' active' : '') +
        '" data-peer="' +
        esc(c.name) +
        '">' +
        '<div class="avatar">' +
        esc(c.name.slice(0, 1)) +
        '</div>' +
        '<div class="rowbody"><div class="rowtop"><span class="rowname">' +
        esc(c.name) +
        '</span><span class="rowtime">' +
        (c.ts ? timeStr(c.ts) : '') +
        '</span></div><div class="rowpreview">' +
        esc(preview) +
        '</div></div>' +
        (c.unread ? '<span class="badge">' + c.unread + '</span>' : '') +
        '</div>';
    });

    if (!html) html = '<div class="empty">暂无会话，等手机连进来</div>';
    els.msgList.innerHTML = html;
  }

  function renderChat() {
    if (window.IM) return;
    var peer = state.peer;
    if (!peer) {
      els.chatTitle.textContent = '选择会话';
      els.chatSub.textContent = '左侧选择一台设备开始对话';
      els.chat.innerHTML = '<div class="empty big">没有选中会话</div>';
      return;
    }
    els.chatTitle.textContent = peer === 'Amoo' ? 'Amoo · 电脑助手' : peer;
    var qa = $('#quickAgent');
    var qc = $('#quickChat');
    if (qa && qc) {
      qa.hidden = peer !== 'Amoo';
      qc.hidden = peer === 'Amoo';
    }
    var isOnline = (state.devices || []).some(function (p) {
      return p.name === peer;
    });
    els.chatSub.textContent =
      peer === 'Amoo'
        ? '说一句话就会在电脑上执行：新建文件夹、列目录、打开、截图、删文件（会先问）'
        : isOnline
          ? '在线'
          : '离线 · 消息会在对方上线后送达';
    var myId = link.self && link.self.id;

    var msgs = state.messages.filter(function (m) {
      return (m.from && m.from.name === peer) || (m.from && m.from.id === myId);
    });

    // 只显示与当前 peer 相关的（本机发出的全部算）
    if (!msgs.length) {
      els.chat.innerHTML = '<div class="empty big">还没有消息，打个招呼</div>';
      return;
    }

    var html = msgs
      .map(function (m) {
        var mine = m.from && m.from.id === myId;
        var t = timeStr(m.ts);
        if (m.t === 'file') {
          return (
            '<div class="bubble ' +
            (mine ? 'me' : 'them') +
            ' filebubble" data-fid="' +
            esc(m.id) +
            '">' +
            '<div class="fname">' +
            esc(m.name || '文件') +
            '</div>' +
            '<div class="fmeta">' +
            bytes(m.size || 0) +
            ' · <span class="fpct">' +
            (mine ? '已发送' : '接收中') +
            '</span></div>' +
            '<div class="ftrack"><div class="fprog"></div></div>' +
            '<div class="ftime">' +
            t +
            '</div></div>'
          );
        }
        if (m.kind === 'notice') {
          return (
            '<div class="bubble ' +
            (mine ? 'me' : 'them') +
            ' notice"><div class="apptag">' +
            esc(m.app || '通知') +
            '</div>' +
            (m.title ? '<div class="ntitle">' + esc(m.title) + '</div>' : '') +
            '<div class="body">' +
            esc(m.body) +
            '</div>' +
            (m.key ? '<div class="nreply" data-nkey="' + esc(m.key) + '" data-napp="' +
              esc(m.app || '') + '" data-nconv="' + esc(m.conv || '') + '">回复</div>' : '') +
            '<div class="ftime">' + t + '</div></div>'
          );
        }
        if (m.kind === 'agent') {
          return (
            '<div class="bubble ' +
            (mine ? 'me' : 'them') +
            ' agent"><div class="apptag">' +
            (m.ok === false ? 'Amoo · 没做成' : 'Amoo · 已执行') +
            '</div><div class="body pre">' +
            esc(m.body) +
            '</div><div class="ftime">' +
            t +
            '</div></div>'
          );
        }
        if (m.kind === 'clip') {
          return (
            '<div class="bubble ' +
            (mine ? 'me' : 'them') +
            '"><div class="cliptag">剪贴板</div><div class="body mono">' +
            esc(m.body) +
            '</div><div class="ftime">' +
            t +
            '</div></div>'
          );
        }
        return (
          '<div class="bubble ' +
          (mine ? 'me' : 'them') +
          '"><div class="body">' +
          esc(m.body) +
          '</div><div class="ftime">' +
          t +
          '</div></div>'
        );
      })
      .join('');
    els.chat.innerHTML = html;
    els.chat.scrollTop = els.chat.scrollHeight;
  }

  function renderCapsule() {
    // 实况窗口已经去掉，元素不在就什么都不用做
    if (!els.capsuleBadge || !els.capsuleList) return;
    var recent = state.messages.slice(-4).reverse();
    var total = Object.keys(state.unread).reduce(function (a, k) {
      return a + state.unread[k];
    }, 0);
    els.capsuleBadge.textContent = total;
    els.capsuleBadge.style.display = total ? 'inline-block' : 'none';
    if (!recent.length) {
      els.capsuleList.innerHTML = '<div class="capempty">暂无新动态</div>';
      return;
    }
    els.capsuleList.innerHTML = recent
      .map(function (m) {
        return (
          '<div class="capitem" data-peer="' +
          esc(m.from ? m.from.name : '') +
          '"><span class="capdot"></span><div class="captext"><b>' +
          esc(m.from ? m.from.name : '') +
          '</b> ' +
          esc(
            m.t === 'file'
              ? '[文件] ' + m.name
              : m.kind === 'notice'
                ? '[' + (m.app || '通知') + '] ' + String(m.body || '')
                : String(m.body || '')
          ) +
          '</div><span class="captime">' +
          timeStr(m.ts) +
          '</span></div>'
        );
      })
      .join('');
  }

  function fmtTokens(n) {
    n = Number(n || 0);
    if (!n) return '0';
    if (n >= 1000000) return (n / 1000000).toFixed(n >= 10000000 ? 0 : 1) + 'M';
    if (n >= 1000) return (n / 1000).toFixed(n >= 10000 ? 0 : 1) + 'K';
    return String(n);
  }

  function fmtBytes(n) {
    n = Number(n || 0);
    if (!n) return '';
    var g = n / 1073741824;
    if (g >= 1) return (g >= 10 ? g.toFixed(0) : g.toFixed(1)) + 'G';
    return Math.round(n / 1048576) + 'M';
  }

  function loadPhoneInfo() {
    fetch('/api/phone-info', { credentials: 'same-origin' })
      .then(function (r) { return r.json(); })
      .then(function (j) { state.phoneInfo = j || {}; renderStatus(); })
      .catch(function () {});
  }

  function renderStatus() {
    var online = (state.devices || []).filter(function (p) {
      return p.role !== 'desktop';
    }).length;
    var pi = state.phoneInfo || {};
    if (pi.ok) {
      var bits = [pi.name || '手机'];
      if (pi.battery !== undefined && pi.battery !== null && pi.battery !== '') {
        bits.push('电量 ' + pi.battery + '%' + (pi.charging ? '（充电中）' : ''));
      }
      if (pi.ip) bits.push(pi.ip);
      var free = fmtBytes(pi.storageFree), total = fmtBytes(pi.storageTotal);
      if (free && total) bits.push('可用 ' + free + ' / ' + total);
      els.statusLeft.textContent = bits.join(' · ');
      els.statusLeft.title = '房间 ' + state.room + ' · 在线设备 ' + online + ' · ' + (state.online ? '通道正常' : '通道断开');
    } else {
      els.statusLeft.textContent = '房间 ' + state.room + ' · 在线设备 ' + online + ' · ' + (state.online ? '通道正常' : '通道断开');
    }
    if (info.mode) els.statusRight.textContent = 'v' + info.version + ' · ' + info.mode + (state.muted ? ' · 已静音' : '');
  }

  /* ---------- Amoo 任务 ---------- */
  var taskEls = {
    panel: $('#taskPanel'),
    chat: $('#chatPanel'),
    devBar: $('#taskDevBar'),
    list: $('#taskList'),
    stats: $('#taskStats'),
    badge: $('#taskBadge'),
    colTitle: $('#taskColTitle'),
    tdTitle: $('#tdTitle'),
    tdSub: $('#tdSub'),
    taskChat: $('#taskChat'),
    pending: $('#taskPending'),
    queue: $('#taskQueue'),
    input: $('#taskInput'),
    tdStart: $('#tdStart'),
    tdDone: $('#tdDone'),
    tdDel: $('#tdDel'),
  };

  // 输入框跟着内容长高：文字全部可见，超过上限才滚动
  function growOf(el, minH, maxH) {
    if (!el) return;
    el.style.height = 'auto';
    var h = el.scrollHeight + 2;
    if (h < minH) h = minH;
    if (h > maxH) h = maxH;
    el.style.height = h + 'px';
  }
  function bindGrow(el, minH, maxH) {
    if (!el) return;
    var run = function () { growOf(el, minH, maxH); };
    el.addEventListener('input', run);
    el.addEventListener('focus', run);
    // 窗口宽度变了换行也会变，重新算一次
    window.addEventListener('resize', run);
    run();
  }

  var PHONE_TABS = { gallery: '图库', files: '文件', calendar: '日历', weather: '天气', calls: '通话', sms: '短信' };

  var STUDIO_URL = 'https://studio.stepx.com';
  var studioLoaded = false;
  var studioNative = false;   // 内嵌浏览器起来了就不用 iframe

  // studio stepx：程序内置浏览器，页面铺满内容区，右键自带刷新
  function studioHostRect() {
    var h = document.getElementById('studioHost');
    var r = h ? h.getBoundingClientRect() : null;
    if (!r || r.width < 40 || r.height < 40) return null;
    var d = window.devicePixelRatio || 1;
    return {
      x: Math.round(r.left * d),
      y: Math.round(r.top * d),
      w: Math.round(r.width * d),
      h: Math.round(r.height * d)
    };
  }

  function showStudioFallback() {
    var fr = document.getElementById('studioFrame');
    var fb = document.getElementById('studioFallback');
    if (fr) {
      fr.hidden = false;
      if (!studioLoaded) {
        studioLoaded = true;
        fr.src = STUDIO_URL;
        // 被 X-Frame-Options / CSP 挡掉时 iframe 里是空的，给个兜底按钮
        setTimeout(function () {
          var blank = true;
          try {
            blank = !fr.contentWindow || !fr.contentWindow.location.href ||
              fr.contentWindow.location.href === 'about:blank';
          } catch (e) {
            blank = false;   // 跨域说明已经加载进来了
          }
          if (blank && fb) fb.hidden = false;
        }, 2500);
      }
    }
  }

  // 把内置浏览器铺到内容区
  function openStudio() {
    if (studioNative) {
      studioPlace();
      return;
    }
    var r = studioHostRect();
    if (!r) return;
    fetch('/api/studio?mode=show&x=' + r.x + '&y=' + r.y + '&w=' + r.w + '&h=' + r.h + '&t=' + Date.now(),
      { method: 'POST' })
      .then(function (res) { return res.json(); })
      .then(function (j) {
        if (j && j.ok) {
          studioNative = true;
          var fr = document.getElementById('studioFrame');
          var fb = document.getElementById('studioFallback');
          if (fr) fr.hidden = true;
          if (fb) fb.hidden = true;
        } else {
          showStudioFallback();
        }
      })
      .catch(function () { showStudioFallback(); });
  }

  // 位置变了（窗口缩放、侧栏显隐）就重新贴一次
  function studioPlace() {
    if (!studioNative) return;
    var r = studioHostRect();
    if (!r) return;
    fetch('/api/studio?mode=show&x=' + r.x + '&y=' + r.y + '&w=' + r.w + '&h=' + r.h + '&t=' + Date.now(),
      { method: 'POST' }).catch(function () {});
  }

  function studioHide() {
    if (!studioNative) return;
    fetch('/api/studio?mode=hide&t=' + Date.now(), { method: 'POST' }).catch(function () {});
  }

  function bindStudio() {
    var b = document.getElementById('studioOpen2');
    if (b && !b.getAttribute('data-bound')) {
      b.setAttribute('data-bound', '1');
      b.addEventListener('click', function () {
        fetch('/api/open-url?u=' + encodeURIComponent(STUDIO_URL), { method: 'POST' })
          .catch(function () { window.open(STUDIO_URL, '_blank'); });
      });
    }
    if (!window.__studioResize) {
      window.__studioResize = true;
      window.addEventListener('resize', function () {
        if (state.view === 'studio') setTimeout(studioPlace, 120);
      });
    }
  }

  function showView(v) {
    state.view = v;
    // 切到任务/手机数据等页面时，退出那两个整块面板的模式
    var mn = document.querySelector('.main');
    if (mn) {
      mn.classList.remove('msg-mode'); mn.classList.remove('im-mode');
      mn.classList.remove('set-mode'); mn.classList.remove('phone-mode');
      mn.classList.remove('home-mode');
    }
    // 不在 studio 页就把内置浏览器收起来，别挡着别的页面
    if (v !== 'studio') {
      if (mn) mn.classList.remove('studio-mode');
      studioHide();
    }
    if (v === 'home') {
      if (mn) mn.classList.add('home-mode');
      if (taskEls.panel) taskEls.panel.hidden = true;
      if (phoneEls.panel) phoneEls.panel.hidden = true;
      if (taskEls.chat) taskEls.chat.hidden = true;
      if (els.capsule) els.capsule.classList.remove('hidden');
      // 打开电脑端时刷一次，之后靠右上角「刷新」，不再每次切回来都去问手机
      if (!homeLoadedOnce) { homeLoadedOnce = true; loadHome(); }
      return;
    }
    if (v === 'studio') {
      if (mn) mn.classList.add('studio-mode');
      if (taskEls.panel) taskEls.panel.hidden = true;
      if (phoneEls.panel) phoneEls.panel.hidden = true;
      if (taskEls.chat) taskEls.chat.hidden = true;
      var sp = document.getElementById('studioPanel');
      if (sp) sp.hidden = false;
      openStudio();
      return;
    }
    if (mn) mn.classList.remove('studio-mode');
    studioHide();
    var sp2 = document.getElementById('studioPanel');
    if (sp2) sp2.hidden = true;

    var isPhone = !!PHONE_TABS[v];
    if (mn) mn.classList.toggle('phone-mode', isPhone);
    var lp0 = document.querySelector('.list');
    if (lp0) lp0.hidden = v === 'tasks';
    if (phoneEls.panel) phoneEls.panel.hidden = !isPhone;
    if (taskEls.panel) taskEls.panel.hidden = v !== 'tasks';
    if (taskEls.chat) taskEls.chat.hidden = v === 'tasks' || isPhone;
    // 任务面板是整页列表，实况胶囊会压住右侧按钮，切到任务页时先收起
    if (els.capsule) {
      if (v === 'tasks' || isPhone) els.capsule.classList.add('hidden');
      else els.capsule.classList.remove('hidden');
    }
    if (v === 'tasks') {
      state.taskLevel = 'devices';
      loadDevices();
      // 面板从隐藏变可见时高度才有，等布局好了再贴到底
      setTimeout(function () {
        if (state.curTask) stickTaskChat();
      }, 40);
      setTimeout(function () {
        if (state.curTask) stickTaskChat();
      }, 300);
    }
    if (isPhone) openPhone(v);
  }

  /* ---------- 手机数据（图库 / 文件 / 通话 / 短信） ---------- */
  var phoneEls = {
    panel: null, list: null, title: null, sub: null, refresh: null, back: null,
  };
  var phoneState = { tab: 'gallery', path: '', mode: '', fsClip: null, device: '' };

  var SMS_TYPE = { 1: '收到', 2: '发出', 3: '草稿', 4: '发件箱', 5: '失败', 6: '排队' };
  var CALL_TYPE = { 1: '呼入', 2: '呼出', 3: '未接', 4: '语音信箱', 5: '拒接', 6: '拦截' };

  function phoneApi(path) {
    return fetch(path, { headers: { 'Content-Type': 'application/json' } }).then(function (r) {
      return r.json();
    });
  }

  function openPhone(tab) {
    phoneEls.panel = $('#phonePanel');
    phoneEls.list = $('#phoneList');
    phoneEls.title = $('#phoneTitle');
    phoneEls.sub = $('#phoneSub');
    phoneEls.refresh = $('#phoneRefresh');
    phoneState.tab = tab;
    if (phoneEls.panel) phoneEls.panel.hidden = false;
    if (tab !== 'files') phoneState.path = '';
    if (phoneEls.list) {
      phoneEls.list.classList.remove('calfull');
      phoneEls.list.classList.remove('wxfull');
    }
    if (tab !== 'calendar') { state.calYM = ''; state.calSel = ''; }
    if (phoneEls.title) phoneEls.title.textContent = PHONE_TABS[tab] || '手机数据';
    loadPhone();
  }

  // 天气结果缓存：菜单反复点的时候先把上次的画出来，再后台悄悄换新
  var wxCache = { ts: 0, data: null };
  var WX_TTL = 5 * 60 * 1000;

  // 多台手机时在标题下给一个下拉，选哪台就看哪台的数据
  function renderDevPicker(devs) {
    var box = $('#phoneDevPicker');
    if (!box) return;
    if (!devs || devs.length < 2) { box.innerHTML = ''; return; }
    var html = '<select id="phoneDevSel" style="font-size:11px;padding:1px 5px;border-radius:6px;'
      + 'background:#1c2027;color:#c3ccda;border:1px solid #262d38">';
    html += '<option value=""' + (phoneState.device ? '' : ' selected') + '>自动（最近那台）</option>';
    devs.forEach(function (d) {
      html += '<option value="' + esc(d.id) + '"' + (phoneState.device === d.id ? ' selected' : '') + '>'
        + esc(d.name || d.id) + (d.online ? '' : '（外网快照）') + '</option>';
    });
    html += '</select>';
    box.innerHTML = html;
    var sel = $('#phoneDevSel');
    if (sel) sel.onchange = function () { phoneState.device = this.value; loadPhone(); };
  }

  function loadPhone() {
    if (!phoneEls.list) return;
    var tab = phoneState.tab;
    var fresh = (tab === 'weather') && wxCache.data && (Date.now() - wxCache.ts < WX_TTL);
    if (fresh) {
      renderPhone(wxCache.data);      // 先按缓存画，别让人对着「读取中」等
    } else {
      phoneEls.list.innerHTML = '<div class="taskempty">读取中…</div>';
    }

    // 设备状态和列表数据并行拉，以前是等完状态再拉数据，白白多一个来回
    var devQ = phoneState.device ? ('device=' + encodeURIComponent(phoneState.device)) : '';
    var withDev = function (p) {
      if (!devQ) return p;
      return p + (p.indexOf('?') >= 0 ? '&' : '?') + devQ;
    };
    var statusP = phoneApi(withDev('/api/phone/status')).then(function (st) {
      phoneState.mode = st.mode || '';
      if (phoneEls.sub) {
        var t = PHONE_TABS[tab] + ' · ' + (st.modeText || '未知');
        if (st.device) t += ' · ' + st.device;
        phoneEls.sub.textContent = t;
        renderDevPicker(st.devices || []);
      }
      return st;
    }).catch(function () { return null; });

    var dataP;
    if (tab === 'gallery') dataP = phoneApi(withDev('/api/phone/media?limit=60'));
    else if (tab === 'calendar') dataP = phoneApi(withDev('/api/phone/calendar?days=30'));
    else if (tab === 'weather') dataP = phoneApi(withDev('/api/phone/weather'));
    else if (tab === 'sms') dataP = phoneApi(withDev('/api/phone/sms?limit=80'));
    else if (tab === 'calls') dataP = phoneApi(withDev('/api/phone/calls?limit=80'));
    else dataP = phoneApi(withDev('/api/phone/files?path=' + encodeURIComponent(phoneState.path || '')));

    Promise.all([statusP, dataP])
      .then(function (r) {
        var j = r[1];
        if (!j) return;
        if (tab === 'weather' && j && j.items && j.items.length) {
          wxCache.ts = Date.now();
          wxCache.data = j;
        }
        // 记住手机回的真实目录（默认是 /storage/emulated/0），拖文件时要传到这里
        if (tab === 'files' && j && j.path) {
          phoneState.path = j.path;
          phoneState.parent = j.parent || '';
        }
        renderPhone(j);
      })
      .catch(function () {
        if (phoneEls.list && !fresh) phoneEls.list.innerHTML = '<div class="taskempty">读取失败，检查连接</div>';
      });
  }

  /* 从电脑拖进来的文件：图片进相册目录，其它进下载目录 */
  function dropToPhone(fileList) {
    var files = Array.prototype.slice.call(fileList || []);
    if (!files.length) return;
    var tab = phoneState.tab;
    // 在「文件」页拖进来就放到当前浏览的这个目录；其它页才回退默认目录
    var dir = (tab === 'files') ? (phoneState.path || '/storage/emulated/0') : '';
    var n = 0, fail = 0;
    toast('正在传到手机：0/' + files.length);
    (function next(i) {
      if (i >= files.length) {
        toast(fail ? ('传到手机：成功 ' + n + ' 个，失败 ' + fail + ' 个')
                   : ('已传到手机：' + n + ' 个'));
        if (tab === 'gallery' || tab === 'files') loadPhone();
        return;
      }
      var f = files[i];
      var isImg = /^image\//.test(f.type || '');
      var target = dir || (isImg ? '/storage/emulated/0/Pictures' : '/storage/emulated/0/Download');
      fetch('/api/phone/drop?path=' + encodeURIComponent(target) +
            '&name=' + encodeURIComponent(f.name || ('收到-' + Date.now())), {
        method: 'POST',
        headers: { 'Content-Type': 'application/octet-stream' },
        body: f,
      })
        .then(function (r) { return r.json(); })
        .then(function (j) {
          if (j && j.ok) n++; else fail++;
        })
        .catch(function () { fail++; })
        .then(function () {
          toast('正在传到手机：' + (i + 1) + '/' + files.length);
          next(i + 1);
        });
    })(0);
  }

  /* 日历：左边整月（跟手机日历同款），右边当天日程 */
  function calKey(d) {
    return d.getFullYear() + '-' + ('0' + (d.getMonth() + 1)).slice(-2) + '-' + ('0' + d.getDate()).slice(-2);
  }

  function calEventsOn(key) {
    return (state.calEvents || []).filter(function (ev) {
      return calKey(new Date(Number(ev.start))) === key;
    });
  }

  function renderCalendar() {
    var list = phoneEls.list;
    if (!list) return;
    var evs = state.calEvents || [];
    var now0 = new Date();
    if (!state.calYM) state.calYM = now0.getFullYear() + '-' + ('0' + (now0.getMonth() + 1)).slice(-2);
    if (!state.calSel) {
      var today0 = calKey(now0);
      state.calSel = calEventsOn(today0).length ? today0
        : (evs.length ? calKey(new Date(Number(evs[0].start))) : today0);
    }

    var ym = state.calYM.split('-');
    var y = Number(ym[0]), m = Number(ym[1]);
    var first = new Date(y, m - 1, 1);
    var startIdx = (first.getDay() + 6) % 7;
    var days = new Date(y, m, 0).getDate();
    var todayKey = calKey(now0);

    var cells = '';
    for (var i = 0; i < startIdx; i++) cells += '<div class="calcell out"></div>';
    for (var d = 1; d <= days; d++) {
      var key = y + '-' + ('0' + m).slice(-2) + '-' + ('0' + d).slice(-2);
      var n = calEventsOn(key).length;
      var luTxt = (typeof lunarLabel === 'function') ? lunarLabel(y, m, d) : '';
      var isFest = /春节|元宵|端午|七夕|中秋|重阳|腊八|元旦|情人节|妇女节|劳动节|儿童节|国庆节|圣诞/.test(luTxt);
      var cls = 'calcell';
      if (key === todayKey) cls += ' today';
      if (key === state.calSel) cls += ' sel';
      cells += '<div class="' + cls + '" data-caldate="' + key + '">' +
        '<b class="caldnum">' + d + '</b>' +
        '<span class="callu' + (isFest ? ' fest' : '') + '">' + esc(luTxt) + '</span>' +
        (n ? '<i class="calevmark"></i>' : '') + '</div>';
    }

    var sel = state.calSel;
    var dayEvents = calEventsOn(sel);
    var sd = new Date(sel + 'T00:00:00');
    var wk = '日一二三四五六'.charAt(sd.getDay());

    var al = null;
    try { al = almanac(sd.getFullYear(), sd.getMonth() + 1, sd.getDate()); } catch (e) { al = null; }

    var agenda = dayEvents.length
      ? dayEvents.map(function (ev) {
          var st = new Date(Number(ev.start));
          var en = new Date(Number(ev.end));
          var range = ev.allDay ? '全天'
            : ('0' + st.getHours()).slice(-2) + ':' + ('0' + st.getMinutes()).slice(-2) + ' - ' +
              ('0' + en.getHours()).slice(-2) + ':' + ('0' + en.getMinutes()).slice(-2);
          return '<div class="agitem"><div class="agtime">' + range + '</div>' +
            '<div class="agbody"><div class="agtitle">' + esc(ev.title || '（无标题）') + '</div>' +
            (ev.location ? '<div class="agloc">' + esc(ev.location) + '</div>' : '') +
            (ev.desc ? '<div class="agdesc">' + esc(ev.desc) + '</div>' : '') +
            '</div></div>';
        }).join('')
      : '<div class="taskempty">这天没有安排</div>';

    list.classList.add('calfull');
    list.innerHTML =
      '<div class="callayout">' +
        '<div class="calleft">' +
          '<div class="calbar">' +
            '<div class="calym">' + y + '年' + m + '月</div>' +
            '<button class="caltoday" data-caltoday="1">今天</button>' +
            '<button class="calarrow" data-calnav="-1" title="上个月">‹</button>' +
            '<button class="calarrow" data-calnav="1" title="下个月">›</button>' +
            '<button class="caladd" data-caladd="1" title="新建日程">＋</button>' +
          '</div>' +
          '<div class="calweek">' + ['周一', '周二', '周三', '周四', '周五', '周六', '周日']
            .map(function (w) { return '<span>' + w + '</span>'; }).join('') + '</div>' +
          '<div class="calgrid">' + cells + '</div>' +
          (al ? '<div class="almanac">' +
            '<div class="algline">' + al.lunar + '　' + al.yearText + ' ' + al.monthText + ' ' + al.dayText + '</div>' +
            '<div class="alrow"><b class="badge yi">宜</b><span>' + al.yi + '</span></div>' +
            '<div class="alrow"><b class="badge ji">忌</b><span>' + al.ji + '</span></div>' +
            '</div>' : '') +
        '</div>' +
        '<div class="calright">' +
          '<div class="calrhead">' + sel + ' 星期' + wk +
            (al ? '<em class="callu">' + al.lunar + '</em>' : '') +
            '<span>' + dayEvents.length + ' 项</span></div>' +
          '<div class="calrlist">' + agenda + '</div>' +
        '</div>' +
      '</div>';
  }

  /* 新建事件：四种类型，字段各按手机端那套来 */
  var KIND_DEF = [
    { key: 'event', name: '日程', icon: '▤' },
    { key: 'birthday', name: '生日', icon: '🎂' },
    { key: 'anniversary', name: '纪念日', icon: '🎁' },
    { key: 'countdown', name: '倒数日', icon: '▦' }
  ];

  function calKindBody(kind, sel) {
    var remindCard =
      '<div class="card">' +
        '<div class="row"><div class="rowtext"><div class="rt">提醒</div>' +
          '<div class="rs" id="evRemindText">提前 1 天 09:00</div></div>' +
          '<select id="evRemind" class="calsel">' +
            '<option value="-1">不提醒</option>' +
            '<option value="0">准时</option>' +
            '<option value="5">提前 5 分钟</option>' +
            '<option value="10">提前 10 分钟</option>' +
            '<option value="30">提前 30 分钟</option>' +
            '<option value="60">提前 1 小时</option>' +
            '<option value="1440" selected>提前 1 天 09:00</option>' +
          '</select></div>' +
        '<div class="row"><div class="rowtext"><div class="rt">提醒方式</div>' +
          '<div class="rs">通知提醒</div></div><span class="chev">›</span></div>' +
      '</div>';

    if (kind === 'birthday') {
      return '<div class="card">' +
          '<div class="bigrow"><input id="evTitle" class="bigfield" placeholder="寿星" />' +
            '<button class="plusbtn" id="evPlus" title="再加一位">＋</button></div>' +
          '<input id="evDesc" class="plain desc" placeholder="备注" />' +
        '</div>' +
        '<div class="card"><div class="row"><div class="rowtext">' +
          '<input id="evBirthDate" class="bigfield" type="date" value="' + sel + '" /></div>' +
          '<span class="chev">▾</span></div></div>' +
        remindCard;
    }
    if (kind === 'anniversary') {
      return '<div class="card">' +
          '<input id="evTitle" class="bigfield" placeholder="相恋、结婚…" />' +
          '<input id="evDesc" class="plain desc" placeholder="备注" />' +
        '</div>' +
        '<div class="card"><div class="row"><div class="rowtext">' +
          '<input id="evAnnDate" class="bigfield" type="date" value="' + sel + '" />' +
          '<div class="rs">将会每年在设置的纪念日到来前提醒</div></div>' +
          '<span class="chev">▾</span></div></div>' +
        remindCard;
    }
    if (kind === 'countdown') {
      return '<div class="card">' +
          '<input id="evTitle" class="bigfield" placeholder="标题" />' +
          '<input id="evDesc" class="plain desc" placeholder="备注" />' +
        '</div>' +
        '<div class="card"><div class="row"><div class="rowtext">' +
          '<input id="evCountDate" class="bigfield" type="date" value="' + sel + '" /></div>' +
          '<span class="chev">▾</span></div></div>';
    }
    return '<div class="card"><input id="evTitle" class="bigfield" placeholder="日程标题" /></div>' +
      '<div class="card">' +
        '<div class="row"><span class="lbl">全天</span><span class="grow"></span>' +
          '<span class="switch" id="evAllDaySw"><i></i></span></div>' +
        '<div class="row"><span class="lbl">开始</span><span class="grow"></span>' +
          '<div class="pickcol">' +
            '<input id="evStartDate" class="pill" type="date" value="' + sel + '" />' +
            '<input id="evStartTime" class="pill" type="time" value="09:30" />' +
          '</div></div>' +
        '<div class="row"><span class="lbl">结束</span><span class="grow"></span>' +
          '<div class="pickcol">' +
            '<input id="evEndDate" class="pill" type="date" value="' + sel + '" />' +
            '<input id="evEndTime" class="pill" type="time" value="10:30" />' +
          '</div></div>' +
        '<div class="row loc"><span class="pin">◎</span>' +
          '<input id="evLoc" class="plain" placeholder="地点" /></div>' +
      '</div>' +
      '<div class="card">' +
        '<div class="row"><div class="rowtext"><div class="rt">提醒</div>' +
          '<div class="rs" id="evRemindText">提前 10 分钟</div></div>' +
          '<select id="evRemind" class="calsel">' +
            '<option value="-1">不提醒</option>' +
            '<option value="0">准时</option>' +
            '<option value="5">提前 5 分钟</option>' +
            '<option value="10" selected>提前 10 分钟</option>' +
            '<option value="30">提前 30 分钟</option>' +
            '<option value="60">提前 1 小时</option>' +
            '<option value="1440">提前 1 天</option>' +
          '</select></div>' +
        '<div class="row"><div class="rowtext"><div class="rt">提醒方式</div>' +
          '<div class="rs">通知提醒</div></div><span class="chev">›</span></div>' +
      '</div>' +
      '<div class="card">' +
        '<div class="row"><div class="rowtext"><div class="rt">重复</div>' +
          '<div class="rs" id="evRepeatText">一次性活动</div></div>' +
          '<select id="evRepeat" class="calsel">' +
            '<option value="">一次性活动</option>' +
            '<option value="DAILY">每天</option>' +
            '<option value="WEEKLY">每周</option>' +
            '<option value="MONTHLY">每月</option>' +
            '<option value="YEARLY">每年</option>' +
          '</select></div>' +
      '</div>' +
      '<div class="card">' +
        '<div class="row"><div class="rowtext"><div class="rt">账号</div>' +
          '<div class="rs">系统日历</div></div><span class="chev">›</span></div>' +
        '<input id="evDesc" class="plain desc" placeholder="备注" />' +
      '</div>';
  }

  function openCalAdd() {
    var old = document.getElementById('calAddMask');
    if (old) old.remove();
    var sel = state.calSel || calKey(new Date());
    var mask = document.createElement('div');
    mask.id = 'calAddMask';
    mask.className = 'calmask';
    mask.innerHTML =
      '<div class="sheet">' +
        '<div class="sheet-head">' +
          '<button class="sheet-cancel" id="evCancel">取消</button>' +
          '<div class="sheet-title">新建事件</div>' +
          '<button class="sheet-save off" id="evSave" disabled>保存</button>' +
        '</div>' +
        '<div class="sheet-body"><div id="evBody"></div>' +
          '<div class="sheet-hint" id="evHint"></div></div>' +
      '</div>';
    document.body.appendChild(mask);

    var kind = 'event';
    var body = document.getElementById('evBody');
    var saveEl = document.getElementById('evSave');
    var keepTitle = '';

    function fillTitle(id, val) {
      var e = document.getElementById(id);
      if (e) e.value = val || '';
    }

    function refreshSave() {
      var t = document.getElementById('evTitle');
      var ok = !!(t && (t.value || '').trim().length > 0);
      saveEl.disabled = !ok;
      saveEl.classList.toggle('off', !ok);
    }

    function wire() {
      var t = document.getElementById('evTitle');
      if (t) t.addEventListener('input', refreshSave);
      fillTitle('evTitle', keepTitle);
      refreshSave();
      var sw = document.getElementById('evAllDaySw');
      if (sw) {
        var on = false;
        sw.onclick = function () {
          on = !on;
          sw.classList.toggle('on', on);
          var a = document.getElementById('evStartTime'), b2 = document.getElementById('evEndTime');
          if (a) a.style.visibility = on ? 'hidden' : 'visible';
          if (b2) b2.style.visibility = on ? 'hidden' : 'visible';
        };
      }
      var rs = document.getElementById('evRemind');
      if (rs) rs.onchange = function () {
        document.getElementById('evRemindText').textContent = this.options[this.selectedIndex].textContent;
      };
      var rp = document.getElementById('evRepeat');
      if (rp) rp.onchange = function () {
        document.getElementById('evRepeatText').textContent = this.options[this.selectedIndex].textContent;
      };
      var plus = document.getElementById('evPlus');
      if (plus) plus.onclick = function () {
        toast('先只支持一位寿星');
      };
    }

    function renderKinds() {
      var tabs = KIND_DEF.map(function (k) {
        return '<div class="kind' + (k.key === kind ? ' on' : '') + '" data-kind="' + k.key + '">' +
          '<i class="ki">' + k.icon + '</i><span>' + k.name + '</span></div>';
      }).join('');
      body.innerHTML = '<div class="kinds">' + tabs + '</div>' + calKindBody(kind, sel);
      wire();
    }

    body.addEventListener('click', function (e) {
      var k = e.target.closest('[data-kind]');
      if (!k) return;
      var cur = document.getElementById('evTitle');
      keepTitle = cur ? cur.value : '';
      kind = k.getAttribute('data-kind');
      renderKinds();
    });

    renderKinds();

    function close() { mask.remove(); }
    document.getElementById('evCancel').onclick = close;
    mask.onclick = function (e) { if (e.target === mask) close(); };

    saveEl.onclick = function () {
      var hint = document.getElementById('evHint');
      var title = ((document.getElementById('evTitle') || {}).value || '').trim();
      var desc = ((document.getElementById('evDesc') || {}).value || '').trim();
      if (!title) return;
      var payload = { title: title, desc: desc, repeat: '', remindMinutes: -1, allDay: false };
      var targetDate = sel;

      if (kind === 'event') {
        var sd = document.getElementById('evStartDate').value;
        var ed = document.getElementById('evEndDate').value || sd;
        var st = document.getElementById('evStartTime').value || '09:30';
        var en = document.getElementById('evEndTime').value || '10:30';
        var allDay = document.getElementById('evAllDaySw').classList.contains('on');
        var sMs, eMs;
        if (allDay) {
          sMs = new Date(sd + 'T00:00:00').getTime();
          eMs = new Date(ed + 'T00:00:00').getTime() + 86400000;
        } else {
          sMs = new Date(sd + 'T' + st + ':00').getTime();
          eMs = new Date(ed + 'T' + en + ':00').getTime();
          if (eMs <= sMs) eMs = sMs + 3600000;
        }
        payload.start = sMs; payload.end = eMs; payload.allDay = allDay;
        payload.location = ((document.getElementById('evLoc') || {}).value || '').trim();
        payload.remindMinutes = Number(document.getElementById('evRemind').value);
        payload.repeat = document.getElementById('evRepeat').value;
        targetDate = sd;
      } else if (kind === 'birthday' || kind === 'anniversary') {
        var df = document.getElementById('ev' + (kind === 'birthday' ? 'Birth' : 'Ann') + 'Date');
        var dv = df ? df.value : '';
        if (!dv) { hint.textContent = '选个日期'; return; }
        var dObj = new Date(dv + 'T00:00:00');
        payload.start = dObj.getTime();
        payload.end = payload.start + 86400000;
        payload.allDay = true;
        payload.repeat = 'YEARLY';
        payload.remindMinutes = Number((document.getElementById('evRemind') || {value: 1440}).value);
        targetDate = dv;
      } else {
        var cf = document.getElementById('evCountDate');
        var cv = cf ? cf.value : '';
        if (!cv) { hint.textContent = '选个日期'; return; }
        var cObj = new Date(cv + 'T00:00:00');
        payload.start = cObj.getTime();
        payload.end = payload.start + 86400000;
        payload.allDay = true;
        payload.remindMinutes = -1;
        targetDate = cv;
      }

      hint.textContent = '正在保存…';
      fetch('/api/phone/calendar/add', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
        .then(function (r) { return r.json(); })
        .then(function (j) {
          if (j && j.ok) {
            close();
            toast('已添加到手机日历');
            state.calSel = targetDate;
            state.calYM = targetDate.slice(0, 7);
            loadPhone();
          } else {
            hint.textContent = (j && j.error) || '保存失败';
          }
        })
        .catch(function () { hint.textContent = '保存失败，检查连接'; });
    };
  }

  function wxWeekday(ds, idx) {
    if (idx === 0) return '今天';
    if (idx === 1) return '明天';
    var d = new Date(ds + 'T00:00:00');
    return '周' + '日一二三四五六'.charAt(d.getDay());
  }

  function wxMd(ds) {
    if (!ds || ds.length < 10) return '';
    return Number(ds.slice(5, 7)) + '/' + Number(ds.slice(8, 10));
  }

  function wxCard(w) {
    var days = (w.daily || []).slice(0, 5);
    var hours = (w.hours || []).slice(0, 6);

    var hourHtml = hours.map(function (h) {
      return '<div class="wxhour"><span class="wht">' + h.temp + '°</span>' +
        '<span class="whi">' + esc(h.icon || '') + '</span>' +
        '<span class="whh">' + esc(h.hour || '') + '</span>' +
        '<span class="whr">' + esc(h.rain || '无雨') + '</span></div>';
    }).join('');
    if (!hourHtml) hourHtml = '<div class="wxhour"><span class="whr">暂无</span></div>';

    // 温度曲线
    var maxs = days.map(function (d) { return d.max; });
    var mins = days.map(function (d) { return d.min; });
    var hi = Math.max.apply(null, maxs.concat([1]));
    var lo = Math.min.apply(null, mins);
    var span = Math.max(1, hi - lo);
    var colW = 74, gap = 10, chartH = 62, pad = 26;
    var W = days.length * colW + (days.length - 1) * gap;
    var yOf = function (v) { return pad + (hi - v) / span * chartH; };
    var xOf = function (i) { return i * (colW + gap) + colW / 2; };

    var polyHi = days.map(function (d, i) { return xOf(i) + ',' + yOf(d.max); }).join(' ');
    var polyLo = days.map(function (d, i) { return xOf(i) + ',' + yOf(d.min); }).join(' ');
    var labels = days.map(function (d, i) {
      return '<text x="' + xOf(i) + '" y="' + (yOf(d.max) - 8) + '" class="svghi">' + d.max + '°</text>' +
        '<text x="' + xOf(i) + '" y="' + (yOf(d.min) + 16) + '" class="svglo">' + d.min + '°</text>';
    }).join('');
    var svg = '<svg class="wxtrend" width="' + W + '" height="' + (chartH + pad * 2 + 10) + '">' +
      '<polyline points="' + polyHi + '" fill="none" stroke="#e8b05a" stroke-width="1.6" />' +
      '<polyline points="' + polyLo + '" fill="none" stroke="#5b9ce0" stroke-width="1.6" />' +
      labels + '</svg>';

    var headRow = days.map(function (d, i) {
      return '<div class="wxdcol"><div class="wname">' + wxWeekday(d.date, i) + '</div>' +
        '<div class="wdate">' + wxMd(d.date) + '</div></div>';
    }).join('');
    var iconRow = days.map(function (d) {
      return '<div class="wxdcol"><span class="wdicon">' + esc(d.icon || '') + '</span>' +
        '<span class="wdtext">' + esc(d.text || '') + '</span></div>';
    }).join('');
    var nightRow = days.map(function (d) {
      return '<div class="wxdcol"><span class="wdicon sm">' + esc(d.nightIcon || '') + '</span>' +
        '<span class="wdtext">' + esc(d.text || '') + '</span></div>';
    }).join('');
    var aqiRow = days.map(function () {
      var t = w.aqiText || '';
      var cls = t === '优' ? 'good' : t === '良' ? 'ok' : t ? 'bad' : '';
      return '<div class="wxdcol"><span class="aqi ' + cls + '">' + esc(t || '--') + '</span></div>';
    }).join('');

    return '<div class="wxcard' + (w.here ? ' here' : '') + '">' +
      '<div class="wxhead"><span class="wxcity">' + esc(w.name || '') + '</span>' +
        (w.here ? '<span class="wxtag">当前</span>' : '') +
        (w.here ? '' : '<button class="wxdel" data-wxdel="' + esc(w.name || '') + '">×</button>') +
      '</div>' +
      '<div class="wxnow">' +
        '<span class="wxbig">' + esc(w.icon || '') + '</span>' +
        '<span class="wxtemp">' + (w.temp == null ? '--' : w.temp) + '°</span>' +
        '<div class="wxnowmeta">' + esc(w.text || '') +
          '<em>' + (days[0] ? (days[0].min + '° / ' + days[0].max + '°') : '') +
          '　体感 ' + (w.feels == null ? '--' : w.feels) + '°　湿度 ' +
          (w.humidity == null ? '--' : w.humidity) + '%</em></div>' +
      '</div>' +
      '<div class="wxsec">短时预报</div>' +
      '<div class="wxhours">' + hourHtml + '</div>' +
      '<div class="wxdays2">' +
        '<div class="wxdhead">' + headRow + '</div>' +
        '<div class="wxdicons">' + iconRow + '</div>' +
        svg +
        '<div class="wxdnight">' + nightRow + '</div>' +
        '<div class="wxdaq">' + aqiRow + '</div>' +
      '</div>' +
      '<button class="wxmore" data-wxmore="1">查看 15 天预报</button>' +
      (w.summary ? '<div class="wxsum"><span>天气概况</span>' + esc(w.summary) + '</div>' : '') +
      '</div>';
  }

  /* 15 天预报 */
  function openWx15(cityName) {
    var w = null;
    (state.wxItems || []).forEach(function (it) { if (it.name === cityName) w = it; });
    if (!w) { toast('先刷新一下'); return; }
    var old = document.getElementById('wx15Mask');
    if (old) old.remove();
    var rows = (w.daily || []).map(function (d, i) {
      var dt = new Date(d.date + 'T00:00:00');
      var wk = '日一二三四五六'.charAt(dt.getDay());
      return '<div class="wx15row"><span class="d">' + wxMd(d.date) + ' 周' + wk + '</span>' +
        '<span class="i">' + esc(d.icon || '') + '</span>' +
        '<span class="t">' + esc(d.text || '') + '</span>' +
        '<span class="n">' + d.min + '° / ' + d.max + '°</span></div>';
    }).join('');
    var mask = document.createElement('div');
    mask.id = 'wx15Mask';
    mask.className = 'calmask';
    mask.innerHTML = '<div class="sheet wxsheet"><div class="sheet-head">' +
      '<button class="sheet-cancel" id="wx15Close">关闭</button>' +
      '<div class="sheet-title">' + esc(cityName) + ' · 15 天预报</div><span style="width:38px"></span></div>' +
      '<div class="sheet-body"><div class="wx15list">' + rows + '</div></div></div>';
    document.body.appendChild(mask);
    document.getElementById('wx15Close').onclick = function () { mask.remove(); };
    mask.onclick = function (e) { if (e.target === mask) mask.remove(); };
  }

  /* 加城市 */
  function openWxAdd() {
    var old = document.getElementById('wxAddMask');
    if (old) old.remove();
    var mask = document.createElement('div');
    mask.id = 'wxAddMask';
    mask.className = 'calmask';
    mask.innerHTML =
      '<div class="sheet wxsheet">' +
        '<div class="sheet-head"><button class="sheet-cancel" id="wxCancel">取消</button>' +
        '<div class="sheet-title">添加城市</div><span style="width:38px"></span></div>' +
        '<div class="sheet-body">' +
          '<div class="card"><input id="wxQ" class="bigfield" placeholder="输入城市名，比如 成都" /></div>' +
          '<div id="wxRes" class="wxres"></div>' +
        '</div>' +
      '</div>';
    document.body.appendChild(mask);
    var q = document.getElementById('wxQ');
    var res = document.getElementById('wxRes');
    q.focus();
    var timer = null;
    q.addEventListener('input', function () {
      clearTimeout(timer);
      var v = q.value.trim();
      if (!v) { res.innerHTML = ''; return; }
      res.innerHTML = '<div class="taskempty">搜索中…</div>';
      timer = setTimeout(function () {
        fetch('/api/phone/weather/search?q=' + encodeURIComponent(v))
          .then(function (r) { return r.json(); })
          .then(function (j) {
            var items = (j && j.items) || [];
            if (!items.length) { res.innerHTML = '<div class="taskempty">没找到这个城市</div>'; return; }
            res.innerHTML = items.map(function (it) {
              return '<div class="wxitem" data-wxname="' + esc(it.name) + '" data-lat="' + it.lat +
                '" data-lon="' + it.lon + '"><span>' + esc(it.name) + '</span>' +
                '<em>' + esc(it.admin || '') + '</em></div>';
            }).join('');
          })
          .catch(function () { res.innerHTML = '<div class="taskempty">搜索失败</div>'; });
      }, 320);
    });
    res.addEventListener('click', function (e) {
      var it = e.target.closest('[data-wxname]');
      if (!it) return;
      fetch('/api/phone/weather/city', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          op: 'add', name: it.getAttribute('data-wxname'),
          lat: Number(it.getAttribute('data-lat')), lon: Number(it.getAttribute('data-lon')),
        }),
      }).then(function (r) { return r.json(); })
        .then(function (j) {
          if (j && j.ok) { mask.remove(); toast('已添加'); loadPhone(); }
          else toast((j && j.error) || '添加失败');
        });
    });
    document.getElementById('wxCancel').onclick = function () { mask.remove(); };
    mask.onclick = function (e) { if (e.target === mask) mask.remove(); };
  }

  function fmtTime(ms) {
    if (!ms) return '';
    var d = new Date(Number(ms));
    var now = new Date();
    var hm = ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
    if (d.toDateString() === now.toDateString()) return hm;
    return (d.getMonth() + 1) + '-' + ('0' + d.getDate()).slice(-2) + ' ' + hm;
  }

  function fmtSize(n) {
    n = Number(n || 0);
    if (n > 1048576) return (n / 1048576).toFixed(1) + 'M';
    if (n > 1024) return Math.round(n / 1024) + 'K';
    return n + 'B';
  }

  function renderPhone(j) {
    var list = phoneEls.list;
    if (!list) return;
    if (j.ok === false) {
      list.innerHTML = '<div class="taskempty">' + esc(j.error || '读不到数据') + '</div>';
      return;
    }
    var items = j.items || [];
    var tab = phoneState.tab;

    if (tab === 'gallery') {
      if (!items.length) {
        list.innerHTML = '<div class="taskempty">相册里没有照片</div>';
        return;
      }
      var html =
        '<div style="display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:10px;padding:4px">';
      items.forEach(function (m) {
        var dl = '/api/phone/mediafile?id=' + encodeURIComponent(m.id) +
          '&name=' + encodeURIComponent(m.name || '');
        html +=
          '<a class="gcard" draggable="true" href="' + dl + '" download="' + esc(m.name || 'photo') + '"' +
          ' data-name="' + esc(m.name || '') + '" data-dl="' + dl + '"' +
          ' data-mime="' + esc((m.mime || 'application/octet-stream')) + '"' +
          ' style="background:#171a20;border-radius:10px;overflow:hidden;display:block;text-decoration:none;position:relative">' +
          (m.video
            ? '<div style="height:120px;display:flex;align-items:center;justify-content:center;color:#8b93a3">视频</div>'
            : '<img loading="lazy" draggable="false" src="/api/phone/thumb?id=' + encodeURIComponent(m.id) +
              '" style="width:100%;height:120px;object-fit:cover;display:block" />') +
          '<div style="padding:6px 8px;font-size:11px;color:#9aa3b2">' +
          '<div style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">' + esc(m.name || '') + '</div>' +
          '<div>' + fmtTime(m.date) + ' · ' + fmtSize(m.size) + '</div></div>' +
          '<span class="dragtip">拖到电脑桌面</span></a>';
      });
      list.innerHTML = html + '</div>';
      return;
    }

    if (tab === 'files') {
      var rows = '';
      var clip = phoneState.fsClip;
      var pasteBtn = clip
        ? '<div class="tops"><button class="mini fspaste" data-paste="1" title="粘贴到当前文件夹">粘贴</button></div>'
        : '';
      if (j.parent) {
        rows +=
          '<div class="taskitem dirrow" data-dir="' + esc(j.parent) + '"><div class="tick">↑</div>' +
          '<div class="tbody"><div class="ttitle">返回上级</div></div>' + pasteBtn + '</div>';
      } else if (clip) {
        rows +=
          '<div class="taskitem dirrow"><div class="tick">⌂</div>' +
          '<div class="tbody"><div class="ttitle">已在最上层</div></div>' + pasteBtn + '</div>';
      }
      items.forEach(function (f) {
        // 文件和文件夹都能拖到桌面：文件直传，文件夹由手机打包成 zip
        var dl = f.dir
          ? '/api/phone/zip?path=' + encodeURIComponent(f.path) + '&name=' + encodeURIComponent(f.name)
          : '/api/phone/file?path=' + encodeURIComponent(f.path) + '&name=' + encodeURIComponent(f.name);
        rows +=
          '<div class="taskitem fitem" draggable="true"' +
          (f.dir ? ' data-dir="' + esc(f.path) + '"' : ' data-file="' + esc(f.path) + '"') +
          ' data-path="' + esc(f.path) + '" data-name="' + esc(f.name) + '"' +
          ' data-isdir="' + (f.dir ? 1 : 0) + '"' +
          ' data-dl="' + esc(dl) + '"' +
          ' data-mime="' + (f.dir ? 'application/zip' : 'application/octet-stream') + '">' +
          '<div class="tick">' + (f.dir ? '▨' : '▪') + '</div>' +
          '<div class="tbody"><div class="ttitle">' + esc(f.name) + '</div>' +
          '<div class="tmeta"><span>' + (f.dir ? '文件夹' : fmtSize(f.size)) + '</span><span>' +
          fmtTime(f.mtime) + '</span></div></div>' +
          '<div class="tops"><span class="mini">' + (f.dir ? '进入 ›' : '下载') + '</span></div>' +
          '</div>';
      });
      list.innerHTML = rows || '<div class="taskempty">这个目录是空的</div>';
      return;
    }

    if (tab === 'calendar') {
      state.calEvents = items || [];
      renderCalendar();
      return;
    }

    if (tab === 'weather') {
      var ws = j.items || [];
      state.wxItems = ws;
      if (!ws.length) {
        list.innerHTML = '<div class="taskempty">' + esc(j.error || '还没读到天气') + '</div>';
        return;
      }
      list.classList.add('wxfull');
      list.innerHTML = '<div class="wxrow">' +
        ws.map(wxCard).join('') +
        '<button class="wxadd" data-wxadd="1"><span>＋</span>添加城市</button></div>';
      return;
    }

    if (tab === 'sms') {
      list.innerHTML = items
        .map(function (m, i) {
          return (
            '<div class="taskitem"><div class="tick">✉</div>' +
            '<div class="tbody"><div class="ttitle">' + esc(m.address || '未知号码') + '</div>' +
            '<div class="tdetail">' + esc(m.body || '') + '</div>' +
            '<div class="tmeta"><span>' + (SMS_TYPE[m.type] || '短信') + '</span><span>' +
            fmtTime(m.date) + '</span>' +
            (m.address ? '<span class="smsreply" data-sms="' + esc(m.address) + '">回复</span>' : '') +
            '</div></div></div>'
          );
        })
        .join('') || '<div class="taskempty">没有短信</div>';
      bindSmsReply();
      return;
    }

    list.innerHTML = items
      .map(function (c) {
        return (
          '<div class="taskitem"><div class="tick">☏</div>' +
          '<div class="tbody"><div class="ttitle">' + esc(c.name || c.number || '未知号码') + '</div>' +
          '<div class="tdetail">' + esc(c.number || '') + '</div>' +
          '<div class="tmeta"><span>' + (CALL_TYPE[c.type] || '通话') + '</span><span>' +
          (c.duration ? Math.round(c.duration) + ' 秒' : '') + '</span><span>' +
          fmtTime(c.date) + '</span></div></div></div>'
        );
      })
      .join('') || '<div class="taskempty">没有通话记录</div>';
  }

  // 短信回复：电脑上直接发，手机负责真正发出去
  function bindSmsReply() {
    $$('#phoneList .smsreply').forEach(function (b) {
      if (b.getAttribute('data-bound')) return;
      b.setAttribute('data-bound', '1');
      b.addEventListener('click', function (ev) {
        ev.stopPropagation();
        var to = b.getAttribute('data-sms') || '';
        var txt = window.prompt('回复 ' + to, '');
        if (txt == null || !String(txt).trim()) return;
        fetch('/api/phone/reply', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ kind: 'sms', to: to, text: String(txt).trim() })
        }).then(function (r) { return r.json(); }).then(function (j) {
          if (j && j.ok) toast('已发送');
          else toast((j && j.error) || '发送失败');
        }).catch(function () { toast('发送失败'); });
      });
    });
  }

  // 通知回复：走通知自带的「回复」动作，不用打开 App
  function replyNotice(key, app, conv) {
    if (!key) { toast('这条通知不能回复（应用没提供回复入口）'); return; }
    var txt = window.prompt('回复 ' + (conv || app || ''), '');
    if (txt == null || !String(txt).trim()) return;
    fetch('/api/phone/reply', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ kind: 'notice', key: key, text: String(txt).trim() })
    }).then(function (r) { return r.json(); }).then(function (j) {
      if (j && j.ok) toast('已回复');
      else toast((j && j.error) || '回复失败');
    }).catch(function () { toast('回复失败'); });
  }

  function taskTime(ms) {
    if (!ms) return '';
    var d = new Date(ms);
    var now = new Date();
    var sameDay =
      d.getFullYear() === now.getFullYear() &&
      d.getMonth() === now.getMonth() &&
      d.getDate() === now.getDate();
    var hm = ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
    return sameDay ? hm : d.getMonth() + 1 + '-' + ('0' + d.getDate()).slice(-2) + ' ' + hm;
  }

  /* ---------- 首页 ---------- */
  var homeEls = {
    panel: $('#homePanel'),
    sub: $('#homeSub'),
    cards: $('#homeCards'),
    tasks: $('#homeTasks'),
    refresh: $('#homeRefresh'),
    more: $('#homeMoreTasks'),
  };

  function fmtWhen(ts) {
    if (!ts) return '';
    var d = new Date(Number(ts));
    if (!d.getTime()) return '';
    var now = new Date();
    var sameDay = d.toDateString() === now.toDateString();
    function p2(n) { return n < 10 ? '0' + n : '' + n; }
    if (sameDay) return p2(d.getHours()) + ':' + p2(d.getMinutes());
    return (d.getMonth() + 1) + '/' + d.getDate();
  }

  function homeCard(label, icon, pillText, pillCls, big, small, subLeft, subRight, ratio) {
    var html = '<div class="hcard">' +
      '<div class="hcardhead"><span class="hcardlabel"><i>' + icon + '</i>' + esc(label) + '</span>' +
      (pillText ? '<span class="hpill ' + (pillCls || '') + '">' + esc(pillText) + '</span>' : '') +
      '</div>' +
      '<div class="hbig">' + esc(big || '—') + (small ? '<small>' + esc(small) + '</small>' : '') + '</div>';
    if (typeof ratio === 'number') {
      html += '<div class="hbar"><span style="width:' + Math.max(2, Math.min(100, ratio)) + '%"></span></div>';
    }
    if (subLeft || subRight) {
      html += '<div class="hsub"><span>' + esc(subLeft || '') + '</span><span>' + esc(subRight || '') + '</span></div>';
    }
    return html + '</div>';
  }

  // 首页只在启动时自动拉一次，往后手动刷新
  var homeLoadedOnce = false;

  /* ---------- 远程操控手机：截屏轮询 + 点按/滑动/三大金刚键 ---------- */
  var mirror = { dev: '', name: '', timer: null, busy: false, w: 0, h: 0, mode: '' };

  function mirrorHint(t) {
    var el = $('#mirrorHint');
    if (el) el.textContent = t || '';
  }

  // 独立弹窗：系统级窗口，能拖到电脑端窗口外面、能最小化
  function openMirror(dev, name) {
    if (!dev) return;
    // 默认竖屏比例、贴电脑端窗口右侧；上次拖过就按上次的来
    var g = null;
    try { g = JSON.parse(localStorage.getItem('steplink.mirror.geom') || 'null'); } catch (e) { g = null; }
    var availH = window.screen.availHeight || 900;
    var availW = window.screen.availWidth || 1440;
    var w = (g && g.w) ? Math.max(300, Math.min(g.w, availW - 40)) : 420;
    var h = (g && g.h) ? Math.max(400, Math.min(g.h, availH - 40)) : Math.min(availH - 70, 860);
    var left = (g && g.x !== undefined) ? Math.max(0, Math.min(g.x, availW - 120)) : Math.max(0, availW - w - 24);
    var top = (g && g.y !== undefined) ? Math.max(0, Math.min(g.y, availH - 80)) : 40;
    var feat = 'width=' + w + ',height=' + h + ',left=' + left + ',top=' + top + ',' +
      'resizable=yes,scrollbars=no,menubar=no,toolbar=no,location=no,status=no';
    var url = '/mirror.html?device=' + encodeURIComponent(dev) +
      '&name=' + encodeURIComponent(name || '手机');
    var win = null;
    try { win = window.open(url, 'steplink_mirror_' + dev, feat); } catch (e) { win = null; }
    if (win && !win.closed) {
      try { win.focus(); } catch (e) {}
      return;
    }
    // 弹窗被浏览器拦了：退回页内面板，并说明怎么放行
    openMirrorInline(dev, name);
    mirrorHint('弹窗被拦了，已用页内窗口；允许本站弹窗后就是独立窗口');
  }

  function openMirrorInline(dev, name) {
    var panel = $('#mirrorPanel');
    if (!panel || !dev) return;
    bindMirrorOnce();
    mirror.dev = dev;
    mirror.name = name || '手机';
    panel.hidden = false;
    panel.classList.remove('min');
    applyMirrorLayout();
    var t = $('#mirrorName');
    if (t) t.textContent = mirror.name;
    mirrorHint('连接中…');
    mirror.w = 0; mirror.h = 0;
    var img0 = $('#mirrorImg');
    if (img0) {
      img0.onload = function () {
        mirror.w = img0.naturalWidth || mirror.w;
        mirror.h = img0.naturalHeight || mirror.h;
      };
      img0.onerror = null;
      img0.removeAttribute('src');
    }
    // 手机开了投屏就走连续流（快），否则退回截图轮询
    fetch('/api/phone/cast/state?device=' + encodeURIComponent(mirror.dev))
      .then(function (r) { return r.json(); })
      .catch(function () { return {}; })
      .then(function (j) {
        if (j && j.running && (j.age === undefined || j.age < 0 || j.age < 4000)) {
          startCast();
        } else {
          startPoll();
        }
      });
  }

  // 投屏流：multipart/x-mixed-replace，浏览器自己刷帧，不用 JS 解码
  function startCast() {
    var img = $('#mirrorImg');
    if (!img) return;
    mirror.mode = 'cast';
    if (mirror.timer) { clearInterval(mirror.timer); mirror.timer = null; }
    mirrorHint('投屏中');
    img.onerror = function () {
      mirrorHint('投屏断了，切回截图模式');
      img.onerror = null;
      startPoll();
    };
    img.src = '/api/phone/castmjpg?device=' + encodeURIComponent(mirror.dev) + '&t=' + Date.now();
  }

  // 截图模式：手机上没开投屏时用
  function startPoll() {
    mirror.mode = 'poll';
    mirrorHint('截图模式（手机上点「投屏给电脑」能更快）');
    if (mirror.timer) clearInterval(mirror.timer);
    mirrorTick();
    mirror.timer = setInterval(mirrorTick, 420);
  }

  function closeMirror() {
    var panel = $('#mirrorPanel');
    saveMirrorLayout();
    if (panel) panel.hidden = true;
    mirror.dev = '';
    if (mirror.timer) { clearInterval(mirror.timer); mirror.timer = null; }
  }

  // 拉一帧：用 Image 预加载，成功再换 src，避免画面闪烁
  function mirrorTick() {
    if (!mirror.dev || mirror.busy || mirror.mode === 'cast') return;
    mirror.busy = true;
    var probe = new Image();
    probe.onload = function () {
      var img = $('#mirrorImg');
      if (img) {
        img.src = probe.src;
        mirror.w = probe.naturalWidth;
        mirror.h = probe.naturalHeight;
      }
      mirror.busy = false;
      mirrorHint('');
    };
    probe.onerror = function () {
      mirror.busy = false;
      mirrorHint('读不到画面（锁屏或无障碍断开）');
    };
    probe.src = '/api/phone/screen.jpg?device=' + encodeURIComponent(mirror.dev) +
      '&w=720&q=60&t=' + Date.now();
  }

  // 鼠标位置换算成手机屏幕坐标
  function mirrorXY(ev) {
    var img = $('#mirrorImg');
    if (!img) return null;
    var r = img.getBoundingClientRect();
    if (!r.width || !r.height) return null;
    var w = mirror.w || img.naturalWidth || 720;
    var h = mirror.h || img.naturalHeight || 1600;
    var x = Math.round((ev.clientX - r.left) / r.width * w);
    var y = Math.round((ev.clientY - r.top) / r.height * h);
    if (x < 0) x = 0; if (y < 0) y = 0;
    if (x > w - 1) x = w - 1; if (y > h - 1) y = h - 1;
    return { x: x, y: y, w: w, h: h };
  }

  function mirrorCtrl(qs) {
    fetch('/api/phone/ctrl?' + qs + '&device=' + encodeURIComponent(mirror.dev))
      .then(function (r) { return r.json(); })
      .catch(function () { return { ok: false }; })
      .then(function (j) {
        if (j && j.ok === false && j.error) mirrorHint(j.error);
        if (mirror.mode !== 'cast') setTimeout(mirrorTick, 120);
      });
  }

  // 窗口位置和大小记在本地，下次打开还是这个样
  function mirrorLayoutKey() { return 'steplink.mirror.layout'; }

  function saveMirrorLayout() {
    var p = $('#mirrorPanel');
    if (!p || p.hidden) return;
    try {
      var r = p.getBoundingClientRect();
      localStorage.setItem(mirrorLayoutKey(), JSON.stringify({
        left: Math.round(r.left), top: Math.round(r.top),
        width: Math.round(r.width), height: Math.round(r.height)
      }));
    } catch (e) {}
  }

  function applyMirrorLayout() {
    var p = $('#mirrorPanel');
    if (!p) return;
    var lay = null;
    try { lay = JSON.parse(localStorage.getItem(mirrorLayoutKey()) || 'null'); } catch (e) { lay = null; }
    if (!lay || !lay.width) return;
    var maxW = window.innerWidth - 40, maxH = window.innerHeight - 40;
    p.style.width = Math.min(lay.width, maxW) + 'px';
    p.style.height = Math.min(lay.height, maxH) + 'px';
    p.style.left = Math.min(lay.left, window.innerWidth - 120) + 'px';
    p.style.top = Math.min(lay.top, window.innerHeight - 60) + 'px';
    p.style.right = 'auto';
  }

  function bindMirrorWindow() {
    var p = $('#mirrorPanel');
    if (!p || p.dataset.dragbound === '1') return;
    p.dataset.dragbound = '1';
    var head = $('#mirrorHead');

    // 拖动：只认标题栏，别和画面里的点按抢事件
    if (head) {
      var dragging = false, ox = 0, oy = 0;
      head.addEventListener('pointerdown', function (ev) {
        if (ev.target && ev.target.tagName === 'BUTTON') return;
        dragging = true;
        var r = p.getBoundingClientRect();
        ox = ev.clientX - r.left;
        oy = ev.clientY - r.top;
        p.style.right = 'auto';
        p.style.left = r.left + 'px';
        p.style.top = r.top + 'px';
        if (head.setPointerCapture) head.setPointerCapture(ev.pointerId);
        ev.preventDefault();
      });
      head.addEventListener('pointermove', function (ev) {
        if (!dragging) return;
        var nl = ev.clientX - ox, nt = ev.clientY - oy;
        nl = Math.max(-20, Math.min(nl, window.innerWidth - 100));
        nt = Math.max(0, Math.min(nt, window.innerHeight - 40));
        p.style.left = nl + 'px';
        p.style.top = nt + 'px';
      });
      head.addEventListener('pointerup', function () {
        if (!dragging) return;
        dragging = false;
        saveMirrorLayout();
      });
    }

    // 右下角拖动改大小
    var rz = $('#mirrorResize');
    if (rz) {
      var sizing = false, sw = 0, sh2 = 0, sx = 0, sy = 0;
      rz.addEventListener('pointerdown', function (ev) {
        var r = p.getBoundingClientRect();
        sizing = true; sw = r.width; sh2 = r.height; sx = ev.clientX; sy = ev.clientY;
        if (rz.setPointerCapture) rz.setPointerCapture(ev.pointerId);
        ev.preventDefault(); ev.stopPropagation();
      });
      rz.addEventListener('pointermove', function (ev) {
        if (!sizing) return;
        var w = Math.max(260, Math.min(sw + (ev.clientX - sx), window.innerWidth - 40));
        var h = Math.max(240, Math.min(sh2 + (ev.clientY - sy), window.innerHeight - 40));
        p.style.width = w + 'px';
        p.style.height = h + 'px';
      });
      rz.addEventListener('pointerup', function () {
        if (!sizing) return;
        sizing = false;
        saveMirrorLayout();
      });
    }

    var minBtn = $('#mirrorMin');
    if (minBtn) {
      minBtn.addEventListener('click', function (ev) {
        ev.stopPropagation();
        p.classList.toggle('min');
        if (!p.classList.contains('min')) {
          if (mirror.mode === 'poll') mirrorTick();
          else if (mirror.mode === 'cast') startCast();
        }
      });
    }

    // 窗口尺寸变了，画面按比例缩放到框内就行（CSS 已 object-fit）
    window.addEventListener('resize', function () {
      var r = p.getBoundingClientRect();
      if (r.left > window.innerWidth - 60 || r.top > window.innerHeight - 40) {
        p.style.left = Math.max(0, window.innerWidth - r.width - 20) + 'px';
        p.style.top = '20px';
      }
    });
  }

  function bindMirrorOnce() {
    var panel = $('#mirrorPanel');
    if (!panel || panel.dataset.bound === '1') return;
    panel.dataset.bound = '1';
    var closeBtn = $('#mirrorClose');
    if (closeBtn) closeBtn.addEventListener('click', closeMirror);
    bindMirrorWindow();
    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape' && !panel.hidden) closeMirror();
    });

    var img = $('#mirrorImg');
    var down = null;
    if (!img) return;
    img.addEventListener('pointerdown', function (ev) {
      down = mirrorXY(ev);
      if (down && img.setPointerCapture) img.setPointerCapture(ev.pointerId);
      ev.preventDefault();
    });
    img.addEventListener('pointerup', function (ev) {
      if (!down) return;
      var up = mirrorXY(ev);
      var p0 = down;
      down = null;
      ev.preventDefault();
      if (!up) return;
      var dx = up.x - p0.x, dy = up.y - p0.y;
      var dist = Math.sqrt(dx * dx + dy * dy);
      if (dist < 12) {
        mirrorCtrl('act=tap&x=' + p0.x + '&y=' + p0.y);
      } else {
        var ms = Math.min(600, 120 + Math.round(dist / 2));
        mirrorCtrl('act=swipe&x1=' + p0.x + '&y1=' + p0.y + '&x2=' + up.x + '&y2=' + up.y + '&ms=' + ms);
      }
    });
    img.addEventListener('wheel', function (ev) {
      ev.preventDefault();
      var p = mirrorXY(ev);
      if (!p) return;
      var step = Math.round(p.h * 0.45);
      var cx = Math.round(p.w / 2);
      if (ev.deltaY > 0) {
        mirrorCtrl('act=swipe&x1=' + cx + '&y1=' + Math.round(p.h * 0.75) +
          '&x2=' + cx + '&y2=' + (Math.round(p.h * 0.75) - step) + '&ms=200');
      } else {
        mirrorCtrl('act=swipe&x1=' + cx + '&y1=' + Math.round(p.h * 0.3) +
          '&x2=' + cx + '&y2=' + (Math.round(p.h * 0.3) + step) + '&ms=200');
      }
    }, { passive: false });

    $$('#mirrorPanel .mkey').forEach(function (b) {
      b.addEventListener('click', function () {
        mirrorCtrl('act=key&name=' + encodeURIComponent(b.getAttribute('data-key')));
      });
    });
  }

  function loadHome() {
    if (!homeEls.cards) return;
    if (homeEls.sub) homeEls.sub.textContent = '读取中…';
    fetch('/api/phone/overview').then(function (r) { return r.json(); }).catch(function () { return {}; })
      .then(function (j) {
        var list = (j && j.devices) || [];
        var online = list.filter(function (d) { return d.online; }).length;
        if (homeEls.sub) homeEls.sub.textContent = online + ' 台在线 · 共 ' + list.length + ' 台手机';
        if (!list.length) {
          homeEls.cards.innerHTML = '<div class="hempty">还没有手机连进来</div>';
          return;
        }
        homeEls.cards.innerHTML = list.map(function (d) {
          var name = d.name || d.id;
          var pill = d.online ? '<span class="hpill ok">在线</span>' : '<span class="hpill">离线</span>';
          var bat = (d.battery === undefined || d.battery === null || d.battery === '')
            ? '—' : (d.battery + '%' + (d.charging ? ' 充电中' : ''));
          var st = '—';
          if (d.storageTotal) {
            st = fmtBytes(d.storageFree) + ' 可用 / ' + fmtBytes(d.storageTotal);
          }
          var ip = d.addr || d.ip || '—';
          var tk = (d.token_total === undefined || d.token_total === null) ? null : Number(d.token_total);
          var tokenText = tk === null ? '—' : (d.token_loading ? '统计中' : fmtTokens(tk));
          var tasks = (d.tasks === undefined || d.tasks === null) ? '—' : String(d.tasks);
          return '<div class="hcard phonecard" data-homephone="' + esc(d.id) + '">' +
            '<div class="hcardhead"><span class="hcardlabel"><i>▯</i>' + esc(name) + '</span>' +
            '<span class="hheadright">' + pill +
            '<span class="hpill mctrl" data-mirror="' + esc(d.id) + '" data-mname="' + esc(name) + '">控制</span>' +
            '</span></div>' +
            '<div class="hphonegrid">' +
            '<div><span>电量</span><b>' + esc(bat) + '</b></div>' +
            '<div><span>存储</span><b>' + esc(st) + '</b></div>' +
            '<div><span>内网地址</span><b>' + esc(ip) + '</b></div>' +
            '<div><span>Token 用量</span><b>' + esc(tokenText) + '</b></div>' +
            '<div><span>任务</span><b>' + esc(tasks) + '</b></div>' +
            '</div></div>';
        }).join('');
        $$('#homeCards .mctrl').forEach(function (el) {
          el.addEventListener('click', function (ev) {
            ev.stopPropagation();
            openMirror(el.getAttribute('data-mirror'), el.getAttribute('data-mname'));
          });
        });
        $$('#homeCards .phonecard').forEach(function (el) {
          el.addEventListener('click', function () {
            var id = el.getAttribute('data-homephone');
            var one = list.filter(function (d) { return d.id === id; })[0];
            state.activeDevice = id;
            state.activeDeviceName = (one && one.name) || id;
            showView('tasks');
          });
        });
      });
  }

  function renderHomeTasks(tasks) {
    if (!homeEls.tasks) return;
    var list = (tasks || []).slice().sort(function (a, b) {
      var pa = a.pinned ? 1 : 0, pb = b.pinned ? 1 : 0;
      if (pa !== pb) return pb - pa;
      return (b.updatedAt || b.createdAt || 0) - (a.updatedAt || a.createdAt || 0);
    }).slice(0, 8);
    if (!list.length) {
      homeEls.tasks.innerHTML = '<div class="hempty">还没有任务</div>';
      return;
    }
    homeEls.tasks.innerHTML = list.map(function (t) {
      var _s0 = t.status;
      var st = (_s0 === 'done') ? 'done' : (_s0 === 'doing' || _s0 === 'running') ? 'doing' : 'pending';
      var src = String(t.id || '').indexOf('amoo:') === 0 ? 'Amoo' : (t.source === 'phone' ? '手机' : t.source === 'amoo' ? 'Amoo' : '电脑');
      return '<div class="hitem" data-hid="' + esc(t.id) + '">' +
        '<span class="hdot ' + st + '"></span>' +
        '<span class="hitemtitle">' + esc(t.title || '未命名任务') + '</span>' +
        '<span class="hitemsrc">' + esc(src) + '</span>' +
        '<span class="hitemtime">' + esc(fmtWhen(t.updatedAt || t.createdAt)) + '</span></div>';
    }).join('');
    $$('#homeTasks .hitem').forEach(function (r) {
      r.addEventListener('click', function () {
        var id = r.getAttribute('data-hid');
        $$('.navitem').forEach(function (x) { x.classList.remove('active'); });
        var tn = document.querySelector('.navitem[data-nav="tasks"]');
        if (tn) tn.classList.add('active');
        openTaskById(id);
      });
    });
  }

  // 从首页点进某条任务：打开任务面板并选中它
  function openTaskById(id) {
    state.curTask = id;          // 先记下，任务列表读完会按它保留选中
    showView('tasks');
    var t = findTask(id);
    if (t) selectTask(t);
  }

  function taskApi(path, body) {
    var opt = { headers: { 'Content-Type': 'application/json' } };
    if (body) {
      opt.method = 'POST';
      opt.body = JSON.stringify(body);
    }
    // 加个超时：后端卡住时别让界面一直转圈，到点就报错让人重试
    var ctl = window.AbortController ? new AbortController() : null;
    var timer = null;
    if (ctl) {
      opt.signal = ctl.signal;
      timer = setTimeout(function () { try { ctl.abort(); } catch (e) {} }, 20000);
    }
    return fetch(path, opt).then(function (r) {
      return r.json();
    }).finally(function () {
      if (timer) clearTimeout(timer);
    });
  }

  /* 设备横排：手机排第一；同样角色时按通道排，内网优先 */
  var DEV_ORDER = { phone: 0, self: 1, remote: 2 };

  // 设备顺序：手机永远第一，然后本机，再其它电脑；同类按在线、链路、名字排。
  // 房间广播（presence/welcome）给的顺序是不固定的，所有入口都过一遍这个函数。
  function devRank(role) {
    if (role === 'phone' || role === 'mobile') return 0;
    if (role === 'self') return 1;
    return 2;
  }
  function sortDevices(list) {
    return (list || []).slice().sort(function (a, b) {
      if (!a) return 1;
      if (!b) return -1;
      var ra = devRank(a.role), rb = devRank(b.role);
      if (ra !== rb) return ra - rb;
      var oa = a.online === false ? 1 : 0, ob = b.online === false ? 1 : 0;
      if (oa !== ob) return oa - ob;
      var va = VIA_ORDER[a.via] == null ? 3 : VIA_ORDER[a.via];
      var vb = VIA_ORDER[b.via] == null ? 3 : VIA_ORDER[b.via];
      if (va !== vb) return va - vb;
      return String(a.name || a.id || '').localeCompare(String(b.name || b.id || ''));
    });
  }
  var VIA_ORDER = { both: 0, lan: 1, wan: 2, '': 1 };

  function viaText(v) {
    if (v === 'both') return '内外网';
    if (v === 'lan') return '内网';
    if (v === 'wan') return '外网';
    return '';
  }
  // 设备图标用图形，不再用“机/PC/脑”这种汉字方块（会和底色糊成一块色块）
  var SVG_PHONE = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><rect x="7" y="2.5" width="10" height="19" rx="2.4"/><path d="M10.5 18.5h3"/></svg>';
  var SVG_PC = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><rect x="2.5" y="4" width="19" height="12.5" rx="2"/><path d="M8 20.5h8M12 16.5v4"/></svg>';
  function deviceIcon(role) {
    return role === 'phone' ? SVG_PHONE : SVG_PC;
  }
  function roleClass(role) {
    if (role === 'phone') return 'phone';
    if (role === 'self') return 'self';
    return 'remote';   // desktop / bridge / 空值 都兜底，别再出现没有底色的空图标
  }
  // 同一台设备可能走内网和外网各上报一条，按名字合并成一条

  // 内网房间推来的在线设备：只用来刷新「哪条在线、走哪条路」，
  // 不能整体顶掉 /api/devices 那份完整清单，否则来回切设备就会丢条目
  function applyPresence(peers) {
    var list = (state.devices || []).slice();
    var byId = {}, byName = {};
    list.forEach(function (d, i) {
      if (!d) return;
      if (d.id) byId[d.id] = i;
      if (d.name) byName[String(d.name).toLowerCase()] = i;
    });
    (peers || []).forEach(function (p) {
      if (!p) return;
      var idx = null;
      if (p.id && byId[p.id] != null) idx = byId[p.id];
      else if (p.name && byName[String(p.name).toLowerCase()] != null) idx = byName[String(p.name).toLowerCase()];
      if (idx == null) { list.push(p); return; }
      var d = list[idx];
      if (p.online !== false) { d.online = true; d.note = ''; }
      if (p.via) d.via = (d.via === 'wan' || d.via === 'both') ? 'both' : p.via;
      if (p.addr) d.addr = p.addr;
      if (!d.addr && p.lanAddr) d.addr = p.lanAddr;
      if (p.lanAddr) d.lanAddr = p.lanAddr;
      if (!d.role && p.role) d.role = p.role;
      if (!d.name && p.name) d.name = p.name;
    });
    state.devices = sortDevices(list);
  }

  function mergeDevices(list) {
    var out = [], byName = {};
    (list || []).forEach(function (d) {
      if (!d) return;
      var key = String(d.name || d.id || '').trim().toLowerCase();
      if (!key) return;
      var hit = byName[key];
      // 手机可能一条带名字、一条只有 phone:IP，名字对不上时按「同为手机且其中一条没名字」合并
      if (!hit && d.role === 'phone') {
        for (var oi = 0; oi < out.length; oi++) {
          var oc = out[oi];
          if (oc.d.role === 'phone' && (!String(oc.d.name || '').trim() || !String(d.name || '').trim())) {
            hit = oc;
            if (!String(oc.d.name || '').trim() && String(d.name || '').trim()) oc.d.name = d.name;
            break;
          }
        }
      }
      if (!hit) { byName[key] = { d: d, vias: {} }; out.push(byName[key]); return; }
      hit.vias[d.via || ''] = 1;
      if (d.online !== false) hit.d.online = true;
      if (d.role === 'self' && hit.d.role !== 'self') hit.d.role = d.role;
    });
    return out.map(function (x) {
      var d = x.d, n = 0;
      for (var k in x.vias) { if (x.vias[k]) n++; }
      if (n > 1) d.via = 'both';
      return d;
    });
  }
  function deviceRoleOf(id) {
    var list = state.devices || [];
    for (var i = 0; i < list.length; i++) {
      if (list[i] && list[i].id === id) return list[i].role || '';
    }
    return '';
  }

  function deviceKind(role, id) {
    if (role === 'phone') return '我的手机';
    if (role === 'self') return '本机';
    if (role === 'desktop' || role === 'bridge') return '电脑';
    var s0 = String(id || '');
    if (/^p-/.test(s0)) return '我的手机';
    if (/^pc-/.test(s0)) return '电脑';
    return '电脑';
  }

  function loadDevices() {
    state.taskLevel = 'devices';
    if (taskEls.stats) taskEls.stats.textContent = '读取设备…';
    taskApi('/api/devices')
      .then(function (j) {
        var list = sortDevices(j.devices || []);
        state.devices = list;
        state.selfId = j.selfId || '';
        if (!state.activeDevice) {
          var pick = list.filter(function (d) { return d.role === 'phone' && d.online !== false; })[0] ||
            list.filter(function (d) { return d.role === 'self'; })[0] || list[0];
          if (pick) {
            state.activeDevice = pick.id;
            state.activeDeviceName = pick.name || pick.id;
          }
        }
        renderDevBar();
        if (state.activeDevice) loadTasks();
      })
      .catch(function () {
        if (taskEls.stats) taskEls.stats.textContent = '读取设备失败';
      });
  }

  function renderDevBar() {
    if (!taskEls.devBar) return;
    // 任务页只列手机：电脑自己的任务在手机列表里没有意义
    var list = sortDevices(mergeDevices(state.devices || [])).filter(function (d) {
      return d && d.role !== 'desktop' && d.role !== 'self' && String(d.id || '').indexOf('pc-') !== 0;
    });
    // 有些来源没带 role，按设备号前缀补一下，图标和排序才不会错位
    list.forEach(function (d) {
      if (d && !d.role) {
        var s0 = String(d.id || '');
        if (/^p-/.test(s0)) d.role = 'phone';
        else if (/^pc-/.test(s0)) d.role = 'desktop';
      }
    });
    if (!list.length) {
      taskEls.devBar.innerHTML = '<div class="taskempty">还没有手机接入。手机和电脑连同一个 Wi-Fi 就会自动出现。</div>';
      return;
    }
    taskEls.devBar.innerHTML = list.map(function (d) {
      var on = d.id === state.activeDevice ? ' on' : '';
      return '<div class="taskdev' + on + '" data-tdev="' + esc(d.id) + '" data-name="' + esc(d.name || deviceKind(d.role, d.id)) + '">' +
        '<div class="taskdevicon ' + roleClass(d.role) + '">' + deviceIcon(d.role) + '</div>' +
        '<div><div class="taskdevname">' + esc(d.name || deviceKind(d.role, d.id)) + '</div>' +
        '<div class="taskdevmeta">' + deviceKind(d.role, d.id) + ' · ' + (d.online === false ? '离线' : '在线') +
        (viaText(d.via) ? ' · ' + viaText(d.via) : '') + '</div>' +
        (d.note ? '<div class="taskdevwhy">' + esc(d.note) + '</div>' : '') +
        '</div></div>';
    }).join('');
  }

  /* 某台设备的任务：本地缓存先出，再按游标拉增量 */
  function syncKey(dev) { return 'sl_tseq_' + (dev || 'self'); }
  function cacheKey(dev) { return 'sl_tcache_' + (dev || 'self'); }
  function getSeq(dev) { try { return parseInt(localStorage.getItem(syncKey(dev)) || '0', 10) || 0; } catch (e) { return 0; } }
  function setSeq(dev, n) { try { localStorage.setItem(syncKey(dev), String(n || 0)); } catch (e) {} }
  function getCache(dev) {
    try {
      var a = JSON.parse(localStorage.getItem(cacheKey(dev)) || '[]');
      return a instanceof Array ? a : [];
    } catch (e) { return []; }
  }
  // 缓存只留列表要用的字段，对话正文另走 history 接口，别把 localStorage 撑爆
  function thinTask(t) {
    return {
      id: t.id, key: t.key, title: t.title, pinned: !!t.pinned,
      updatedAt: t.updatedAt || 0, createdAt: t.createdAt || 0,
      status: t.status || '', source: t.source || '', virtual: !!t.virtual,
      // 详情正文留在缓存里，否则增量渲染时本地任务的正文会空掉
      detail: typeof t.detail === 'string' ? t.detail.slice(0, 500) : ''
    };
  }
  function setCache(dev, list) {
    try {
      localStorage.setItem(cacheKey(dev), JSON.stringify((list || []).map(thinTask)));
    } catch (e) {}
  }
  function sortTasks(list) {
    return (list || []).slice().sort(function (a, b) {
      if (!!a.pinned !== !!b.pinned) return a.pinned ? -1 : 1;
      return (b.updatedAt || 0) - (a.updatedAt || 0);
    });
  }
  // 增量并进缓存：add/update 覆盖，del 是墓碑，直接去掉
  function applyTaskEvents(dev, events) {
    var map = {};
    getCache(dev).forEach(function (t) { if (t && t.id) map[t.id] = t; });
    (events || []).forEach(function (ev) {
      if (!ev || !ev.id) return;
      if (ev.type === 'del') { delete map[ev.id]; return; }
      if (ev.item) map[ev.id] = ev.item;
    });
    var list = sortTasks(Object.keys(map).map(function (k) { return map[k]; }));
    setCache(dev, list);
    return list;
  }

  function loadTasks() {
    bindTaskNew();
    var dev = state.activeDevice || '';
    state.taskLevel = 'tasks';
    if (taskEls.colTitle) taskEls.colTitle.textContent = (state.activeDeviceName || '任务');

    var cached = getCache(dev);
    if (cached.length) {
      state.tasks = cached;
      hydrateThreads(state.tasks);
      renderTasks();
    } else if (taskEls.stats) {
      taskEls.stats.textContent = '读取中…';
    }

    taskApi('/api/tasks/sync?device=' + encodeURIComponent(dev) + '&since=' + getSeq(dev) + '&t=' + Date.now())
      .then(function (j) {
        if (!j || !j.ok) return fullLoadTasks(dev);
        var list;
        if (j.reset) {
          list = sortTasks(j.items || []);
          setCache(dev, list);
        } else {
          list = applyTaskEvents(dev, j.events || []);
        }
        setSeq(dev, j.seq || 0);
        // 增量偶尔会漏事件（表现为列表比实际少）：条数对不上就整份重拉一次
        var total = parseInt(j.total || 0, 10) || 0;
        if (!j.reset && total > 0 && list.length < total) {
          fullLoadTasks(dev);
          return;
        }
        finishLoadTasks(list);
      })
      .catch(function () { fullLoadTasks(dev); });
  }

  function fullLoadTasks(dev) {
    return taskApi('/api/tasks?device=' + encodeURIComponent(dev) + '&t=' + Date.now())
      .then(function (j) {
        if (!j || !j.ok) {
          if (taskEls.stats) taskEls.stats.textContent = (j && j.error) || '读取失败';
          if (taskEls.list) taskEls.list.innerHTML = '<div class="taskempty">' + esc((j && j.error) || '读取失败') + '</div>';
          return;
        }
        var list = sortTasks(j.tasks || []);
        setCache(dev, list);
        finishLoadTasks(list);
        // 全量回来再对齐一次游标，下次就走了增量
        taskApi('/api/tasks/sync?device=' + encodeURIComponent(dev) + '&since=0')
          .then(function (k) { if (k && k.ok) setSeq(dev, k.seq || 0); })
          .catch(function () {});
      })
      .catch(function () {
        if (taskEls.stats) taskEls.stats.textContent = '读取失败，检查连接';
      });
  }

  function finishLoadTasks(list) {
    state.tasks = list || [];
    hydrateThreads(state.tasks);
    renderTasks();
    if (state.tasks.length) {
      var keep = null;
      state.tasks.forEach(function (t) { if (t.id === state.curTask) keep = t; });
      selectTask(keep || state.tasks[0]);
    } else {
      state.curTask = null;
      renderTaskDetail(null);
    }
  }

  // 记下每条任务是在哪台设备的列表里读到的：发送时只在归属设备一致时才带 id，
  // 否则目标设备找不到这条任务，会当成新任务再建一条
  function tagTaskDev(list) {
    state.taskDev = state.taskDev || {};
    var dev = state.activeDevice || '';
    (list || []).forEach(function (t) { if (t && t.id) state.taskDev[t.id] = dev; });
  }
  function taskDevOf(id) {
    if (!state.taskDev) return '';
    return state.taskDev[id] != null ? state.taskDev[id] : '';
  }

  function renderTasks() {
    if (!taskEls.list) return;
    // 和手机端一致：置顶的在最前，其余按最近更新
    tagTaskDev(state.tasks);
    var list = (state.tasks || []).slice().sort(function (a, b) {
      var pa = a.pinned ? 1 : 0, pb = b.pinned ? 1 : 0;
      if (pa !== pb) return pb - pa;
      return (b.updatedAt || b.createdAt || 0) - (a.updatedAt || a.createdAt || 0);
    });
    if (taskEls.badge) {
      taskEls.badge.textContent = list.length;
      taskEls.badge.hidden = list.length === 0;
    }
    if (taskEls.stats) {
      taskEls.stats.textContent = list.length ? list.length + ' 条任务' : '';
    }
    if (!list.length) {
      taskEls.list.innerHTML = '<div class="taskempty">还没有任务<br/>在下面写一条</div>';
      return;
    }
    taskEls.list.innerHTML = list.map(function (t) {
      var cls = t.id === state.curTask ? 'on' : '';
      return '<div class="taskitem ' + cls + '" data-tid="' + esc(t.id) + '">' +
        '<div class="tbody"><div class="ttitle">' + esc(t.title) + '</div>' +
        (t.pinned ? '<div class="tpin">置顶</div>' : '') +
        (t.executors && t.executors.length && t.status !== 'done'
          ? '<div class="texec">' + esc(t.executors.join('、')) + ' 执行中</div>' : '') + '</div>' +
        '<button class="tmore" data-more="' + esc(t.id) + '" title="更多">⋯</button></div>';
    }).join('');
  }

  /* 任务右侧「⋯」菜单：置顶 / 改名 / 删除 */
  function closeTaskMenu() {
    var m = document.getElementById('taskMenu');
    if (m) m.remove();
  }
  function taskMenu(t, anchor) {
    closeTaskMenu();
    var m = document.createElement('div');
    m.id = 'taskMenu';
    m.className = 'taskmenu';
    var isAmoo = !!amooKeyOf(t);
    m.innerHTML =
      '<div class="tmi" data-act="pin">' + (t.pinned ? '取消置顶' : '置顶') + '</div>' +
      '<div class="tmi" data-act="rename">改名</div>' +
      (isAmoo ? '<div class="tmi" data-act="reload">从 Amoo 重拉</div>' : '') +
      '<div class="tmi danger" data-act="del">删除</div>';
    document.body.appendChild(m);
    var r = anchor.getBoundingClientRect();
    m.style.top = (r.bottom + 4) + 'px';
    m.style.left = Math.max(8, Math.min(r.right - 120, window.innerWidth - 132)) + 'px';

    m.addEventListener('click', function (e) {
      var it = e.target.closest('[data-act]');
      if (!it) return;
      var act = it.getAttribute('data-act');
      closeTaskMenu();
      var dev = state.activeDevice || '';
      if (act === 'pin') {
        taskApi('/api/tasks/update', { device: dev, id: t.id, pinned: !t.pinned })
          .then(function (j) {
            if (j && j.ok === false) { toast(j.error || '操作失败'); return; }
            toast(t.pinned ? '已取消置顶' : '已置顶');
            loadTasks();
          }).catch(function () { toast('操作失败'); });
      } else if (act === 'reload') {
        reloadTaskCache(t.id);
      } else if (act === 'rename') {
        var nv = window.prompt('改成什么名字？', t.title || '');
        if (nv == null) return;
        nv = String(nv).trim();
        if (!nv || nv === t.title) return;
        taskApi('/api/tasks/update', { device: dev, id: t.id, title: nv })
          .then(function (j) {
            if (j && j.ok === false) { toast(j.error || '改名失败'); return; }
            toast('已改名');
            loadTasks();
          }).catch(function () { toast('改名失败'); });
      } else if (act === 'del') {
        var isAmooTask = String(t.id || '').indexOf('amoo:') === 0;
        var ask = isAmooTask ? ('删除「' + (t.title || '') + '」？Amoo 那边也会一起删掉')
                             : ('删除「' + (t.title || '') + '」？');
        if (!window.confirm(ask)) return;
        taskApi('/api/tasks/delete', { device: dev, id: t.id })
          .then(function (j) {
            if (j && j.ok === false) { toast(j.error || '删除失败'); return; }
            // 本地缓存也清掉，别让已删的会话还挂着旧消息
            if (state.threads) delete state.threads[t.id];
            if (state.amooSeq) delete state.amooSeq[t.id];
            if (state.amooLoaded) delete state.amooLoaded[t.id];
            if (state.curTask === t.id) { state.curTask = null; renderTaskDetail(null); }
            toast(j && j.deleted ? '已删除' : '已删除');
            loadTasks();
          }).catch(function () { toast('删除失败'); });
      }
    });
    setTimeout(function () {
      document.addEventListener('click', function h(ev) {
        if (!ev.target.closest('#taskMenu') && !ev.target.closest('[data-more]')) {
          closeTaskMenu();
          document.removeEventListener('click', h);
        }
      });
    }, 0);
  }

  function findTask(id) {
    var out = null;
    (state.tasks || []).forEach(function (t) { if (t.id === id) out = t; });
    return out;
  }

  function selectTask(t) {
    state.curTask = t ? t.id : null;
    renderTasks(null);
    renderTaskDetail(t);
    loadAmooHistory(t);
    loadQueue();
    startAmooPoll();
  }

  // 这条任务背后有没有 Amoo 会话：Amoo 会话自己就是 id；
  // 电脑本机发起的任务 id 是本地生成的，但 owner 里记着云端会话 key，同样要能拉回复
  function amooKeyOf(t) {
    if (!t) return '';
    var id = String(t.id || '');
    if (id.indexOf('amoo:') === 0) return id.slice(5);
    var ow = String(t.owner || '');
    if (ow.indexOf('amoo:') === 0) return ow.slice(5);
    return '';
  }

  // Amoo 会话：先渲染本地缓存，再按 seq 拉增量
  function loadAmooHistory(t, force) {
    var akey = amooKeyOf(t);
    if (!akey) return;
    var id = t.id;
    if (!force && state.amooLoaded && state.amooLoaded[id] === (t.updatedAt || 0)) return;
    var since = (state.amooSeq && state.amooSeq[id]) || 0;
    var q = '/api/tasks/history?id=' + encodeURIComponent('amoo:' + akey) + '&limit=80&since=' + since;
    if (state.activeDevice) q += '&device=' + encodeURIComponent(state.activeDevice);
    q += '&t=' + Date.now();   // 防浏览器缓存：轮询 URL 每次都不同
    fetch(q, { credentials: 'same-origin' })
      .then(function (r) { return r.json(); })
      .then(function (j) {
        if (!j || j.ok === false) return;
        var log = j.log || [];
        state.amooSeq = state.amooSeq || {};
        if (j.seq) state.amooSeq[id] = j.seq;
        if (!log.length) {
          // 游标说已经到 seq 了，但一条消息都没拿到：说明中间跳空了，
          // 把游标归零整段重读一次，别让界面永远停在旧内容
          if (since > 0 && j.seq && j.seq > since) {
            state.amooSeq[id] = 0;
            loadAmooHistory(t, true);
          }
          return;
        }
        mergeThread(id, log);
        // 云端最后一条回复里带了执行者标记，就把执行方和正文回写到任务上
        var lastAmoo = null;
        for (var li = log.length - 1; li >= 0; li--) {
          if ((log[li].who || '') === 'amoo') { lastAmoo = log[li]; break; }
        }
        if (lastAmoo && /[\[（(]\s*执行\s*[:：]/.test(lastAmoo.text || '')) {
          echoExecResult(id, lastAmoo.text || '');
        }
        state.amooLoaded = state.amooLoaded || {};
        state.amooLoaded[id] = t.updatedAt || 0;
        if (state.curTask === id) renderTaskDetail(findTask(id));
      }).catch(function () {});
  }

  // 把云端回复里的执行者标记回写到任务（同一段回复只回写一次）
  function echoExecResult(taskId, text) {
    state.execEchoed = state.execEchoed || {};
    var k = taskId + '|' + String(text).slice(0, 60);
    if (state.execEchoed[k]) return;
    state.execEchoed[k] = 1;
    fetch('/api/tasks/exec', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: taskId, text: text, done: true })
    }).then(function (r) { return r.json(); }).then(function (j) {
      if (j && j.ok) {
        if (String(state.curTask || '') === taskId) renderTaskDetail(findTask(taskId));
        loadTasks();
      }
    }).catch(function () { delete state.execEchoed[k]; });
  }

  // 按 seq 合并，不重复不丢
  function mergeThread(id, log) {
    var cur = threadOf(id);
    var bySeq = {};
    var noSeq = [];
    cur.forEach(function (m) {
      if (m.seq) bySeq[m.seq] = m; else noSeq.push(m);
    });
    log.forEach(function (m) {
      var o = {
        who: m.who || 'amoo', text: m.text || '', file: m.file || '',
        ok: m.ok !== false, ts: m.ts || m.timestamp || 0, seq: m.seq || 0,
        src: m.src || '', think: m.think || '', tools: m.tools || null,
        files: m.files || null, id: m.id || '', state: m.state || ''
      };
      if (o.seq) bySeq[o.seq] = o;
      else noSeq.push(o);
    });
    // 真实消息到了，就把本地垫的那条同文本的去掉，免得一条显示两遍
    var realMe = {};
    log.forEach(function (m) {
      if ((m.who || '') !== 'me' || !m.text) return;
      realMe[textOnly(m.text)] = 1;          // 真实消息的正文是纯文字
    });
    noSeq = noSeq.filter(function (m) {
      if (!m || !m.pending) return true;
      return !realMe[textOnly(m.text)];      // 占位里带着附件行，去掉再比
    });
    var keys = Object.keys(bySeq).map(Number).sort(function (a, b) { return a - b; });
    var out = keys.map(function (k) { return bySeq[k]; });
    state.threads[id] = out.concat(noSeq).slice(-400);
  }

  // 发完消息后按几次间隔去拉真实历史，把 Amoo 的回复等回来
  // 让手机把某个会话的标准结构补一份（连上/重连/首次打开都走这里）
  // 从 Amoo 整段重拉：先清掉本地副本和游标，再按整段读一次。
  // 只在两端对不上号时用，Amoo 那边一条都不动。
  function reloadTaskCache(id) {
    var key = String(id || '').slice(5);
    taskApi('/api/tasks/reload', { id: id })
      .then(function (j) {
        if (!j || !j.ok) { toast((j && j.error) || '重拉失败'); return; }
        if (key) {
          if (state.link2) delete state.link2[key];
          delete state.threads[id];
          state.amooLoaded = state.amooLoaded || {};
          delete state.amooLoaded[id];
          // 游标也要归零，否则增量拉取会「有 seq、没消息」
          if (state.amooSeq) delete state.amooSeq[id];
        }
        var t = findTask(id);
        toast('已从 Amoo 重拉');
        if (t) { loadAmooHistory(t, true); renderTaskDetail(t); }
      })
      .catch(function () { toast('重拉失败'); });
  }

  function link2Sync(conv) {
    if (!link || !link.self || !conv) return;
    var box = state.link2 || (state.link2 = {});
    var cur = box[conv] || (box[conv] = { seq: 0, msgs: [] });
    link._send({ t: 'l2-sync', conv: conv, since: cur.seq || -1 });
  }

  function refreshAmooThread(taskId, delays) {
    var left = (delays || [1500]).slice();
    function step() {
      if (!left.length) return;
      var wait = left.shift();
      setTimeout(function () {
        var t = findTask(taskId);
        if (!t) return;
        state.amooLoaded = state.amooLoaded || {};
        delete state.amooLoaded[taskId];
        loadAmooHistory(t, true);
        step();
      }, wait);
    }
    step();
  }

  // 盯着当前打开的 Amoo 任务：手机那边发的话、Amoo 的回复，几秒内自己冒出来
  var amooPollTimer = null;
  var lastListPoll = 0;
  var lastQueuePoll = 0;
  // 只读模式：电脑端也不去轮询手机，避免和官方 Amoo 抢同一个接收位置
  // 右上角「更新」：查最新版 → 确认 → 下载替换并自动重启
  (function () {
    // 这个文件没有公共的 api()，直接 fetch，并且带 12 秒超时兜底，失败也要把按钮恢复
    function updApi(u, body) {
      var ctl = window.AbortController ? new AbortController() : null;
      var opt = { headers: { 'Content-Type': 'application/json' } };
      if (body) { opt.method = 'POST'; opt.body = JSON.stringify(body); }
      if (ctl) opt.signal = ctl.signal;
      var timer = setTimeout(function () { if (ctl) ctl.abort(); }, 12000);
      return fetch(u, opt).then(function (r) {
        clearTimeout(timer);
        return r.json();
      }).catch(function (e) {
        clearTimeout(timer);
        return { ok: false, error: '请求超时或失败，稍后再试' };
      });
    }
    function bindUpdate() {
      var btn = document.getElementById('updBtn');
      if (!btn || btn.__bound) return;
      btn.__bound = true;
      btn.addEventListener('click', function () {
        btn.disabled = true;
        btn.textContent = '检查中…';
        updApi('/api/update/check').then(function (j) {
          btn.disabled = false;
          btn.textContent = '更新';
          if (!j || !j.ok) { toast((j && j.error) || '检查更新失败'); return; }
          if (!j.newer) { toast('已经是最新版 ' + (j.current || '')); return; }
          var msg = '发现新版本 ' + j.latest + '（当前 ' + j.current + '）\n' + (j.notes || '') + '\n\n现在下载并重启？';
          if (!window.confirm(msg)) return;
          btn.disabled = true;
          btn.textContent = '更新中…';
          updApi('/api/update/apply?confirm=yes', {}).then(function (r) {
            if (r && r.ok) {
              toast('正在更新，程序会自动重启');
              btn.textContent = '重启中…';
            } else {
              btn.disabled = false;
              btn.textContent = '更新';
              toast((r && r.error) || '更新失败');
            }
          }).catch(function () {
            btn.disabled = false;
            btn.textContent = '更新';
            toast('更新失败');
          });
        }).catch(function () {
          btn.disabled = false;
          btn.textContent = '更新';
          toast('检查更新失败');
        });
      });
    }
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', bindUpdate);
    } else {
      bindUpdate();
    }
  })();

  window.SL_READONLY = window.SL_READONLY || false;
  window.reloadReadOnly = function () {
    try {
      api('/api/settings').then(function (j) {
        window.SL_READONLY = !!(j && j.settings && j.settings.readOnly);
      }).catch(function () {});
    } catch (e) {}
  };
  try { setTimeout(window.reloadReadOnly, 800); } catch (e) {}
  function startAmooPoll() {
    if (amooPollTimer) return;
    amooPollTimer = setInterval(function () {
      if (window.SL_READONLY) return;
      if (state.view !== 'tasks') return;
      // 列表本身也要跟着手机变：新会话、最近更新、置顶、删除
      if (state.taskLevel === 'tasks' && Date.now() - lastListPoll > 5000) {
        lastListPoll = Date.now();
        refreshTasksQuiet();
      }
      // 排队消息单独高频拉：手机那边发的话，电脑这边一两秒内就能看到
      if (state.taskLevel === 'tasks' && Date.now() - lastQueuePoll > 4000) {
        lastQueuePoll = Date.now();
        loadQueue();
      }
      var id = state.curTask;
      if (!id) return;
      if (taskEls.chat && taskEls.chat.hidden) return;
      var t = findTask(id);
      if (!t || !amooKeyOf(t)) return;
      loadAmooHistory(t, true);
    }, 3000);   // 只做断线兜底：正常全靠手机推送即时刷新
  }

  // 悄悄刷新列表：不闪「读取中」，不动当前选中的会话
  // 收到手机的推送：游标接得上就直接用，接不上才回退到 HTTP 增量
  function onTasksPush(m) {
    if (!m || state.view !== 'tasks' || state.taskLevel !== 'tasks') return;
    var dev = state.activeDevice || '';
    if (m.reset) {
      if (Date.now() - lastListPoll > 1200) {
        lastListPoll = Date.now();
        loadTasks();
      }
      return;
    }
    var evs = m.events || [];
    if (!evs.length) return;
    var seq = m.seq || 0;
    if (seq && getSeq(dev) === seq - evs.length) {
      var list = applyTaskEvents(dev, evs);
      setSeq(dev, seq);
      state.tasks = list;
      hydrateThreads(state.tasks);
      renderTasks();
      return;
    }
    // 中间漏过事件（断线、切页面），走一次 HTTP 增量补齐
    if (Date.now() - lastListPoll > 1200) {
      lastListPoll = Date.now();
      refreshTasksQuiet();
    }
  }

  function refreshTasksQuiet() {
    var dev = state.activeDevice || '';
    if (!dev) return;
    taskApi('/api/tasks/sync?device=' + encodeURIComponent(dev) + '&since=' + getSeq(dev))
      .then(function (j) {
        if (!j || !j.ok) return;
        var list;
        if (j.reset) {
          list = sortTasks(j.items || []);
          setCache(dev, list);
        } else {
          if (!j.events || !j.events.length) return; // 没变化就不重绘
          list = applyTaskEvents(dev, j.events);
        }
        setSeq(dev, j.seq || 0);
        state.tasks = list;
        renderTasks();
      }).catch(function () {});
  }

  /* 右侧：任务详情对话 */
  // 任务详情的对话存到电脑本地（tasks.json），重开窗口还在
  function hydrateThreads(list) {
    (list || []).forEach(function (t) {
      if (!t || !t.id) return;
      var log = t.log || [];
      if (!log.length) return;
      var cur = state.threads[t.id] || [];
      if (cur.length >= log.length) return;
      state.threads[t.id] = log.map(function (m) {
        return { who: m.who || 'amoo', text: m.text || '', file: m.file || '', ok: m.ok !== false, ts: m.ts || 0 };
      });
    });
  }

  function saveTurn(taskId, turn) {
    if (!taskId) return;
    threadOf(taskId).push(turn);
    var dev = state.activeDevice || '';
    if (dev && dev !== state.selfId) return;   // 别的设备上的任务，不往本机存档里写
    taskApi('/api/tasks/log', { id: taskId, who: turn.who, text: turn.text || '', file: turn.file || '', ok: turn.ok })
      .catch(function () {});
  }

  function threadOf(id) {
    if (!state.threads[id]) state.threads[id] = [];
    return state.threads[id];
  }

  // 未送达的那条：点标签只重发它自己，不影响别的消息
  function retrySend(rid) {
    var t = findTask(state.curTask);
    if (!t || !rid) return;
    var th = threadOf(t.id);
    var msg = null;
    for (var i = th.length - 1; i >= 0; i--) {
      if (th[i] && th[i].rid === rid) { msg = th[i]; break; }
    }
    if (!msg) return;
    var payload = {
      device: state.activeDevice || '',
      title: t.title,
      detail: String(msg.text || '').replace(/\n附件：[^\n]*$/, ''),
      source: 'desktop'
    };
    if (t.id) payload.id = t.id;
    taskApi('/api/tasks', payload).then(function (j) {
      if (!j || j.ok === false) { toast((j && j.error) || '还是没送到'); return; }
      msg.failed = false;
      msg.pending = false;
      renderTaskDetail(findTask(t.id) || t);
      toast('已重新发送');
      refreshAmooThread(t.id, [1200, 3500]);
    }).catch(function () { toast('还是没送到'); });
  }

  document.addEventListener('click', function (ev) {
    var rt = ev.target.closest ? ev.target.closest('[data-retry]') : null;
    if (rt) {
      ev.preventDefault();
      retrySend(rt.getAttribute('data-retry'));
      return;
    }
    var nr = ev.target.closest ? ev.target.closest('[data-nkey]') : null;
    if (nr) {
      ev.preventDefault();
      replyNotice(nr.getAttribute('data-nkey'), nr.getAttribute('data-napp'), nr.getAttribute('data-nconv'));
      return;
    }
    var a = ev.target.closest ? ev.target.closest('a.lnk') : null;
    if (a) {
      ev.preventDefault();
      var href = a.getAttribute('href') || '';
      if (href) window.open(href, '_blank');
      return;
    }
    var h = ev.target.closest ? ev.target.closest('[data-fold]') : null;
    if (!h) return;
    var box = h.parentNode;
    var body = box ? box.querySelector('.tdthinkb') : null;
    var arrow = h.querySelector('.tdfold');
    if (!body) return;
    body.hidden = !body.hidden;
    if (arrow) arrow.textContent = body.hidden ? '▸' : '▾';
  });

  // 自己发过消息、还在等 Amoo 第一条回复的时间点
  function markThinking(id) {
    state.thinkingSince = state.thinkingSince || {};
    state.thinkingSince[id] = Date.now();
  }

  // 还没等到回复就是 true；一旦有 amoo 的消息晚于发出时间，就算回过了
  // 注意：手机端发起的任务电脑端没有 thinkingSince，所以还要看会话尾巴本身
  function thinkActive(id) {
    var since = (state.thinkingSince || {})[id] || 0;
    if (since && Date.now() - since > 30 * 60 * 1000) { delete state.thinkingSince[id]; since = 0; }
    var th0 = threadOf(id);
    if (th0.length) {
      var tail0 = th0[th0.length - 1];
      var ts0 = (tail0 && tail0.ts) || 0;
      // 10 分钟内有动静才算“还在跑”，避免很久以前的消息一直挂着思考中
      var fresh = !ts0 || (Date.now() - ts0 < 10 * 60 * 1000);
      // 尾巴是用户发的（不管手机还是电脑发的）→ 还没回
      if (fresh && tail0 && tail0.who === 'me') return true;
      // 尾巴是 Amoo 但只有思考/工具、还没落正文 → 正在干活
      if (fresh && tail0 && tail0.who !== 'me' && !(tail0.text && String(tail0.text).trim())) return true;
    }
    if (!since) return false;
    var th = threadOf(id);
    for (var i = th.length - 1; i >= 0; i--) {
      var m = th[i];
      if (!m) continue;
      if (m.who !== 'me' && (m.ts || 0) >= since) {
        delete state.thinkingSince[id];
        return false;
      }
    }
    // 历史里根本没有时间戳时，用「最后一条是 assistant」兜底
    var tail = th.length ? th[th.length - 1] : null;
    if (tail && tail.who !== 'me' && tail.text) {
      delete state.thinkingSince[id];
      return false;
    }
    return true;
  }

  // 把任务对话滚到最下面：现在一次、布局后两次，
  // 因为面板从隐藏切回来时高度是 0，当场设 scrollTop 会被夹成 0
  function stickTaskChat() {
    var box = taskEls.taskChat;
    if (!box) return;
    function go() {
      if (box.clientHeight > 0) box.scrollTop = box.scrollHeight;
      else box.scrollTop = box.scrollHeight;
    }
    go();
    if (window.requestAnimationFrame) window.requestAnimationFrame(go);
    setTimeout(go, 60);
    setTimeout(go, 220);
  }


  // 电脑端发起的任务：每 1.5 秒取一次手机那边的增量，显示“正在用什么工具/已经写了多少”
  var _liveBusy = false;
  function liveTick() {
    var box = document.querySelector('.tdlive');
    if (!box || _liveBusy) return;
    var key = box.getAttribute('data-key') || '';
    if (!key) return;
    _liveBusy = true;
    var tk = LS.get('token', '');
    fetch('/api/phone/stream?key=' + encodeURIComponent(key) + (tk ? '&token=' + encodeURIComponent(tk) : ''),
      { cache: 'no-store' })
      .then(function (r) { return r.json(); })
      .then(function (j) {
        _liveBusy = false;
        if (!j || !j.ok) return;
        var bits = [];
        if (j.tool) bits.push('正在用 ' + j.tool);
        if (j.text) bits.push(String(j.text).length + ' 字');
        box.textContent = bits.length ? ' · ' + bits.join(' · ') : '';
      })
      .catch(function () { _liveBusy = false; });
  }
  setInterval(liveTick, 1500);

  function renderTaskDetail(t) {
    if (!taskEls.tdTitle) return;
    if (!t) {
      taskEls.tdTitle.textContent = '选择一条任务';
      taskEls.tdSub.textContent = '左边点一条任务，这里看执行过程和接着聊';
      taskEls.taskChat.innerHTML = '<div class="tdempty">还没有选中任务<br/>左边点一条，或在下面写一条新任务</div>';
      if (taskEls.tdStart) taskEls.tdStart.hidden = true;
      if (taskEls.tdDone) taskEls.tdDone.hidden = true;
      if (taskEls.tdDel) taskEls.tdDel.hidden = true;
      return;
    }
    taskEls.tdTitle.textContent = t.title;
    // 打开会话就向手机要一次标准结构（增量，游标对不上会回全量）
    if (amooKeyOf(t)) {
      try { link2Sync(amooKeyOf(t)); } catch (e) {}
    }
    // 归属设备 + 来源 + 谁在执行，一行说清
    var srcLabel = (t.source === 'phone' ? '手机' : t.source === 'amoo' ? 'Amoo' : t.source === 'remote' ? '远程' : '电脑');
    var devId = t.ownerDevice || '';
    var devLabel = '';
    if (devId) {
      if (deviceRoleOf(devId) === 'phone' || devId === 'phone' || /^p-/.test(devId)) {
        devLabel = '手机任务';
      } else if (devId === state.selfId) {
        devLabel = '电脑任务';
      } else {
        var dn = '';
        (state.devices || []).some(function (d) { if (d.id === devId) { dn = d.name || ''; return true; } return false; });
        devLabel = (dn || '其他设备') + '的任务';
      }
    }
    var execTxt = '';
    if (t.executors && t.executors.length) {
      execTxt = (t.status === 'done')
        ? ' · 已完成（' + t.executors.join('、') + '）'
        : ' · ' + t.executors.join('、') + ' 执行中';
    }
    taskEls.tdSub.textContent = (devLabel ? devLabel + ' · ' : '') + '来自 ' + srcLabel +
      ' · ' + taskTime(t.updatedAt || t.createdAt) + execTxt;
    if (taskEls.tdStart) taskEls.tdStart.hidden = t.status !== 'pending';
    if (taskEls.tdDone) taskEls.tdDone.hidden = t.status === 'done';
    if (taskEls.tdDel) taskEls.tdDel.hidden = false;

    var html = '';
    if (t.detail) {
      html += '<div class="tdline"><div class="tdwho">Amoo' +
        (t.updatedAt || t.createdAt ? '<span class="tdtime">' + esc(taskTime(t.updatedAt || t.createdAt)) + '</span>' : '') +
        '</div><div class="tdbubble">' + mdRender(t.detail) + '</div></div>';
    }
    // 连续的“只有工具调用”合成一行，别一条占一行糊满屏
    var items = [];
    var pend = null;
    // 还在排队的消息只该出现在输入框上面的小字里，别在对话里也来一条
    var qmap = {};
    (state.queueItems || []).forEach(function (q) {
      var k = String((q && q.text) || '').trim();
      if (k) qmap[k] = (qmap[k] || 0) + 1;
    });
    var srcThread = threadOf(t.id).slice();
    var answeredAuth = {};
    srcThread.forEach(function (mm) {
      if (!mm || mm.who !== 'me') return;
      var tx = String(mm.text || '');
      if (tx.indexOf('\u6388\u6743\uff5c') !== 0) return;
      var parts = tx.split('\uff5c');
      if (parts.length >= 3) answeredAuth[parts[2]] = parts[1];
    });
    if (Object.keys(qmap).length) {
      for (var qi = srcThread.length - 1; qi >= 0; qi--) {
        var qm = srcThread[qi];
        if (!qm || qm.who !== 'me') continue;
        var qk = String(qm.text || '').trim();
        if (qmap[qk] > 0) { qmap[qk]--; srcThread.splice(qi, 1); }
      }
    }
    // 这个任务刚被中止过：后面判断「还在跑」时要认这个状态，换个会话不受影响
    var abortedAt = (state.abortedAt && state.abortedAt[t.id]) || 0;
    var stillThinking = true;
    if (abortedAt && Date.now() - abortedAt < 5 * 60 * 1000) stillThinking = false;
    srcThread.forEach(function (m) {
      var me = m.who === 'me';
      var hasText = !!(m.text && String(m.text).trim());
      if (!me && !hasText) {
        if (!pend) pend = { kind: 'think', tools: [], think: '', steps: 0 };
        (m.tools || []).forEach(function (nm) { if (nm && pend.tools.indexOf(nm) < 0) pend.tools.push(nm); });
        if (m.think) pend.think += (pend.think ? '\n' : '') + m.think;
        pend.steps++;
        return;
      }
      if (pend) { items.push(pend); pend = null; }
      items.push(m);
    });
    if (pend) {
      pend.running = stillThinking;
      pend.aborted = !stillThinking && !!abortedAt;
      items.push(pend);
    }
    // 刚发出去、还没等到 Amoo 的答复：显示「思考中…」，并给个中止
    var phoneRt = (state.phoneState && state.phoneState[t.id]) || null;
    var phoneRunning = !!(phoneRt && phoneRt.running);
    if (stillThinking && (phoneRunning || thinkActive(t.id))) {
      var last = srcThread.length ? srcThread[srcThread.length - 1] : null;
      var already = last && last.who === 'me';
      var hasPendingThink = pend && pend.running;
      if (!hasPendingThink) {
        items.push({ kind: 'think', running: true, tools: [], think: '', steps: 0, sent: !!already });
      }
    }
    html += items.map(function (m) {
      if (m.kind === 'think') {
        var tl = (m.running ? '思考中…' : '思考过程');
        if (m.steps > 1) tl += ' · ' + m.steps + ' 步';
        if (m.tools.length) tl += ' · ' + m.tools.slice(0, 3).join('、') + (m.tools.length > 3 ? ' 等' : '');
        var inner = m.think ? '<div class="tdthinkb" hidden>' + esc(m.think) + '</div>' : '';
        var abortBtn = m.running
          ? '<span class="tdabort" data-abort="1">中止</span>'
          : (m.aborted ? '<span class="tdaborted">已中止</span>' : '');
        return '<div class="tdthink"><div class="tdthinkh"' + (m.think ? ' data-fold="1"' : '') + '>' +
          esc(tl) + '<span class="tdlive" data-key="' + esc(t.id || '') + '"></span>' +
          (m.think ? '<span class="tdfold">▸</span>' : '') + abortBtn + '</div>' + inner + '</div>';
      }
      var me = m.who === 'me';
      var whoLabel = me ? (m.src === 'pc' ? '电脑' : '手机') : 'Amoo';
      var think = '';
      if (!me && (m.think || (m.tools && m.tools.length))) {
        var tline = '思考过程';
        if (m.tools && m.tools.length) tline += ' · 调用 ' + m.tools.join('、');
        think = '<div class="tdthink"><div class="tdthinkh" data-fold="1">' + esc(tline) +
          '<span class="tdfold">▸</span></div>' +
          (m.think ? '<div class="tdthinkb" hidden>' + esc(m.think) + '</div>' : '') + '</div>';
      }
      var body = '';
      var auCard = null;
      if (!me && m.text) auCard = parseAuth(m.text);
      if (auCard && !answeredAuth[auCard.id]) {
        return authCardHtml(auCard);
      }
      var hasFiles = !!(m.files && m.files.length);
      if (m.text || hasFiles) {
        var attPath = m.file || attachFromText(m.text);
        var attAll = attachList(m.text);
        // 附件里已经有图片时，正文那条直链是同一张图，再画一次就会重影
        var filesHtml;
        if (hasFiles) {
          filesHtml = linkFilesHtml(m.files);
        } else if (attAll.length > 1) {
          filesHtml = attAll.map(function (p) { return isImgPath(p) ? attHtml(p) : attHtml(p); }).join('');
        } else if (attAll.length === 1) {
          filesHtml = isImgPath(attAll[0]) ? attHtml(attAll[0]) : attHtml(attAll[0]);
        } else {
          filesHtml = attHtml(attPath) + webImgHtml(m.text);
        }
        var failTag = m.failed
          ? '<span class="tdfail" data-retry="' + esc(m.rid || '') + '">未送达 · 点此重试</span>'
          : '';
        body = '<div class="tdline' + (me ? ' me' : '') + '">' +
          '<div class="tdwho">' + esc(whoLabel) +
          (m.ts ? '<span class="tdtime">' + esc(taskTime(m.ts)) + '</span>' : '') + '</div>' +
          failTag +
          '<div class="tdbubble">' + mdRender(textOnly(stripAttachLine(stripAuth(m.text)))) +
          filesHtml + '</div></div>';
      }
      return think + body;
    }).join('');
    if (!html) html = '<div class="tdempty">这条任务还没有执行记录</div>';
    var box = taskEls.taskChat;
    // 用户往上翻着看的时候别把他拽回底部
    var gap = box.scrollHeight - (box.scrollTop + box.clientHeight);
    var stick = gap <= 80 || box.getAttribute('data-task') !== String(t.id);
    var prevH = box.scrollHeight;
    var prevTop = box.scrollTop;
    box.setAttribute('data-task', String(t.id));
    box.innerHTML = html;
    if (!stick && prevH > 0) {
      // 跟手机一样：只是在下面多了新内容，就按撑高的部分补偿一下，
      // 你正在看的那一段不会因为重绘而跳走
      box.scrollTop = prevTop + (box.scrollHeight - prevH);
    }
    if (stick) {
      stickTaskChat();
      // 图片是后加载的，撑高了会把人从底部顶开；还在底部附近就再贴一次
      Array.prototype.forEach.call(box.querySelectorAll('img'), function (im) {
        if (im.complete) return;
        im.addEventListener('load', function () {
          var g = box.scrollHeight - (box.scrollTop + box.clientHeight);
          if (g <= 140) box.scrollTop = box.scrollHeight;
        });
      });
    }
    Array.prototype.forEach.call(box.querySelectorAll('.tdauth-btn'), function (b) {
      b.addEventListener('click', function (e) {
        e.stopPropagation();
        answerAuth(b.getAttribute('data-auth'), b.getAttribute('data-choice'));
      });
    });
    Array.prototype.forEach.call(box.querySelectorAll('.l2img'), function (im) {
      im.addEventListener('click', function (e) {
        e.stopPropagation();
        var hash = im.getAttribute('data-hash');
        var name = im.getAttribute('data-name');
        var thumb = im.getAttribute('src') || '';
        requestLinkMedia('image', hash, name,
          function (u) { showFull(u); },
          function () { if (thumb) showFull(thumb); });
      });
    });
    Array.prototype.forEach.call(box.querySelectorAll('.l2file'), function (d) {
      d.addEventListener('click', function (e) {
        e.stopPropagation();
        var hash = d.getAttribute('data-hash');
        var name = d.getAttribute('data-name') || 'file';
        requestLinkMedia('file', hash, name, function (u) {
          var a = document.createElement('a');
          a.href = u;
          a.download = name;
          document.body.appendChild(a);
          a.click();
          setTimeout(function () { document.body.removeChild(a); }, 200);
        }, null);
      });
    });
    Array.prototype.forEach.call(box.querySelectorAll('.tdabort'), function (b) {
      b.addEventListener('click', function (e) {
        e.stopPropagation();
        abortTask();
      });
    });
  }

  var AUTH_TAG = '[[AUTH]]';

  /** 从助手回复里解析授权请求 */
  function parseAuth(text) {
    if (!text) return null;
    var i = String(text).indexOf(AUTH_TAG);
    if (i < 0) return null;
    var from = i + AUTH_TAG.length;
    var to = String(text).indexOf('\n', from);
    var js = (to < 0 ? String(text).slice(from) : String(text).slice(from, to)).trim();
    try {
      var o = JSON.parse(js);
      if (!o || !o.id) return null;
      return o;
    } catch (e) { return null; }
  }

  /** 正文里把标记行去掉 */
  function stripAuth(text) {
    if (!text || String(text).indexOf(AUTH_TAG) < 0) return text || '';
    return String(text).split('\n').filter(function (l) { return l.indexOf(AUTH_TAG) < 0; }).join('\n');
  }

  /** 授权卡：跟手机端同一套，深灰底、彩色按钮 */
  function authCardHtml(a) {
    return '<div class="tdauth">' +
      '<div class="tdauth-h">\u9700\u8981\u4f60\u786e\u8ba4</div>' +
      '<div class="tdauth-t">' + esc(a.title || '\u4efb\u52a1\u5728\u7b49\u4f60\u6388\u6743') + '</div>' +
      (a.detail ? '<div class="tdauth-d">' + esc(a.detail) + '</div>' : '') +
      '<div class="tdauth-row">' +
      '<button class="tdauth-btn ok" data-auth="' + esc(a.id) + '" data-choice="\u5141\u8bb8\u4e00\u6b21">\u5141\u8bb8\u4e00\u6b21</button>' +
      '<button class="tdauth-btn always" data-auth="' + esc(a.id) + '" data-choice="\u59cb\u7ec8\u5141\u8bb8">\u59cb\u7ec8\u5141\u8bb8</button>' +
      '<button class="tdauth-btn no" data-auth="' + esc(a.id) + '" data-choice="\u62d2\u7edd">\u62d2\u7edd</button>' +
      '</div></div>';
  }

  /** 点按钮：把答复当一条消息发进去，另一端的卡片随之收起 */
  function answerAuth(id, choice) {
    if (!id || !choice) return;
    if (!taskEls.input) return;
    taskEls.input.value = '\u6388\u6743\uff5c' + choice + '\uff5c' + id;
    taskSend();
  }

  function taskSend() {
    var input = taskEls.input;
    if (!input) return;
    var text = String(input.value || '').trim();
    var files = (state.attach || []).slice();
    if (!text && !files.length) return;
    input.value = '';
    growOf(input, 36, 220);
    clearAttach();

    var t = findTask(state.curTask);
    var body = text;
    if (files.length) body += (body ? '\n' : '') + '附件：' + files.join('、');

    if (!t) { addTask(body); return; }

    // 本地先垫一条，标明是电脑发的；等真实历史回来（带 seq）就把它替掉
    if (state.abortedAt) state.abortedAt[t.id] = 0;
    var mine = { who: 'me', src: 'pc', text: body, file: files.join('、'), ts: Date.now(), pending: true,
      rid: 'r' + Date.now().toString(36) };
    threadOf(t.id).push(mine);
    markThinking(t.id);
    if (!(state.activeDevice && state.activeDevice !== state.selfId))
      taskApi('/api/tasks/log', { id: t.id, who: 'me', text: body, file: files.join('、') }).catch(function () {});
    renderTaskDetail(t);
    var dev = state.activeDevice || '';
    {
      var isAmoo = String(t.id || '').indexOf('amoo:') === 0;
      var isPhone = deviceRoleOf(dev) === 'phone' || isAmoo;
      var payload = { device: dev, title: (isPhone || isAmoo) ? t.title : body.slice(0, 80), detail: body, source: 'desktop' };
      // 只有任务确实属于当前设备才带 id：带上就是接着这条做；
      // 跨设备的 id 带过去对方查不到，会另建一条新任务（1.0.25 之前就这么重复出任务的）
      if (t.id && taskDevOf(t.id) === dev) payload.id = t.id;
      taskApi('/api/tasks', payload).then(function (j) {
        if (!j || j.ok === false) {
          // 没真正通过手机发到云端：这条标成未送达，点标签可以只重发这一条
          mine.failed = true;
          mine.pending = false;
          if (state.thinkingSince) delete state.thinkingSince[t.id];
          renderTaskDetail(findTask(t.id) || t);
          toast((j && j.error) || '没送到');
          return;
        }
        var isAmooTask = !!amooKeyOf(t);
        if (isAmooTask) {
          // 有 Amoo 会话：直接回读真实对话，别把「已发送到…」这种回执当成消息
          refreshAmooThread(t.id, [1200, 3500, 8000]);
        } else if (j.phone && j.result) {
          saveTurn(t.id, { who: 'amoo', text: j.result, ok: true, ts: Date.now() });
          renderTaskDetail(findTask(t.id) || t);
        }
        loadTasks();
      }).catch(function () {
        mine.failed = true;
        mine.pending = false;
        if (state.thinkingSince) delete state.thinkingSince[t.id];
        renderTaskDetail(findTask(t.id) || t);
        toast('没送到，点消息前的标签重试');
      });
      return;
    }
  }

  // 中止当前这一轮（发错了能立刻叫停）；排队里的不清理，会接着往下发
  function abortTask() {
    var id = state.curTask;
    var akey = amooKeyOf(findTask(id));
    if (!akey) return;
    fetch('/api/abort?key=' + encodeURIComponent(akey), { credentials: 'same-origin' })
      .then(function (r) { return r.json(); })
      .then(function (j) {
        if (j && j.ok) {
          state.abortedAt = state.abortedAt || {};
          state.abortedAt[id] = Date.now();
          if (state.thinkingSince) delete state.thinkingSince[id];
          toast('已中止，排队里的会接着发');
        } else {
          toast((j && j.error) || '中止失败');
        }
        if (state.curTask === id) renderTaskDetail(findTask(id));
        loadQueue();
        refreshAmooThread(id, [600, 1600]);
      })
      .catch(function () { toast('中止没送到'); });
  }

  // 排队中的消息：小字列在输入框上面，点 ✕ 撤销
  function renderQueue(items, running) {
    var box = taskEls.queue;
    state.queueItems = items || [];
    state.queueRunning = !!running;
    var list = items || [];
    // 排队列表一变，对话也要跟着重画：
    // 排队中的那条本来会被对话里的同名气泡挡住，队列清空后得让它回来
    var sig = list.map(function (q) { return (q && q.id ? q.id : '') + ':' + ((q && q.text) || ''); }).join('|');
    var wasQueued = !!state.queueSig && state.queueSig !== '';
    if (sig !== state.queueSig) {
      state.queueSig = sig;
      // 队列刚清空：那条已经发出去了，把真实对话拉回来，别等下一次刷新
      if (wasQueued && !list.length && state.curTask) {
        refreshAmooThread(state.curTask, [300, 1200, 3000]);
      }
      if (state.curTask) {
        var cur = findTask(state.curTask);
        if (cur) renderTaskDetail(cur);
      }
    }
    if (!box) return;
    if (!list.length) {
      box.hidden = true;
      box.innerHTML = '';
      return;
    }
    box.hidden = false;
    box.innerHTML = list.map(function (q) {
      var t = String(q.text || '');
      if (t.length > 40) t = t.slice(0, 40) + '…';
      return '<div class="tdqrow"><span class="tdqtext">排队中 · ' + esc(t) + '</span>' +
        '<span class="tdqx" data-qid="' + esc(q.id || '') + '" title="撤销">✕</span></div>';
    }).join('');
    $$('#taskQueue .tdqx').forEach(function (x) {
      x.addEventListener('click', function () {
        cancelQueue(x.getAttribute('data-qid'));
      });
    });
  }

  function loadQueue() {
    var id = state.curTask;
    var akey = amooKeyOf(findTask(id));
    if (!akey || !taskEls.queue) return;
    var q = '/api/queue?key=' + encodeURIComponent(akey);
    if (state.activeDevice) q += '&device=' + encodeURIComponent(state.activeDevice);
    q += '&t=' + Date.now();
    fetch(q, { credentials: 'same-origin' })
      .then(function (r) { return r.json(); })
      .then(function (j) {
        if (!j || j.ok === false) return;
        var now = { running: !!j.running, items: j.items || [] };
        state.phoneState = state.phoneState || {};
        var prev = state.phoneState[id];
        var same = prev && prev.running === now.running &&
          JSON.stringify(prev.items || []) === JSON.stringify(now.items || []);
        state.phoneState[id] = now;
        renderQueue(now.items, now.running);
        if (!same && state.curTask === id) {
          var ct = findTask(id);
          if (ct) renderTaskDetail(ct);
        }
      })
      .catch(function () {});
  }

  function cancelQueue(qid) {
    if (!qid) return;
    taskApi('/api/queue/cancel', { key: state.curTask, id: qid }).then(function (j) {
      if (j && j.ok === false) return toast(j.error || '撤销失败');
      toast('已撤销');
      loadQueue();
    });
  }

  function bindTaskNew() {
    var btn = document.getElementById('taskNew');
    if (!btn || btn.getAttribute('data-bound')) return;
    btn.setAttribute('data-bound', '1');
    btn.addEventListener('click', function () {
      var v = window.prompt('新建任务：要做什么？', '');
      if (v == null) return;
      v = String(v).trim();
      if (!v) return;
      addTask(v);
    });
  }

  function addTask(title) {
    var v = String(title || '').trim();
    if (!v) return;
    var dev = state.activeDevice || '';
    taskApi('/api/tasks', { device: dev, title: v.slice(0, 80), detail: v, source: 'desktop' }).then(function (j) {
      if (j && j.ok === false) return toast(j.error || '添加失败');
      // 建完就选中它，不然下一条消息又被当成新任务
      var nt = (j && j.task) || (j && j.tasks && j.tasks[0]) || null;
      if (nt && nt.id) {
        state.taskDev = state.taskDev || {};
        state.taskDev[nt.id] = dev;
        state.curTask = nt.id;
      }
      toast('已添加');
      loadTasks();
      if (nt && nt.id) selectTask(findTask(nt.id) || nt);
    });
  }

  /* 附件：路径 -> 名字 / 缩略图地址 / 大图查看 */
  function attName(p) { return String(p || '').split(/[\\/]/).pop(); }
  function isImgPath(p) {
    return /\.(png|jpe?g|gif|webp|bmp|svg|ico|heic|heif|avif|tiff?)$/i.test(String(p || ''));
  }
  var IMG_URL_RE = /(https?:\/\/[^\s<>"'）)】\]`，。；]+\.(?:png|jpe?g|gif|webp|bmp|heic|heif|avif|svg|ico|tiff?)(?:\?[^\s<>"'）)】\]`，。；]*)?)/gi;

  function isImgPath(p) {
    return /\.(png|jpe?g|gif|webp|bmp)(\?|#|$)/i.test(String(p || ''));
  }

  function webImgHtml(text) {
    var raw = String(text || '');
    var out = [];
    var seen = {};
    IMG_URL_RE.lastIndex = 0;
    var m;
    while ((m = IMG_URL_RE.exec(raw)) !== null) {
      var u = trimUrl(m[1] || m[0]);
      if (!u || seen[u]) continue;
      seen[u] = 1;
      out.push('<img class="thumb" src="' + esc(u) + '" data-full="' + esc(u) + '"/>');
      if (out.length >= 4) break;
    }
    if (!out.length) return '';
    return '<div class="thumbrow">' + out.join('') + '</div>';
  }

  function attUrl(p) {
    var tk = LS.get('token', '');
    var path = String(p || '');
    // 相册选出来的是 content:// ，走手机端的读取接口，不能当电脑本地路径处理
    if (/^(content:|file:)/.test(path)) {
      return '/api/phone/file?path=' + encodeURIComponent(path) +
        (tk ? '&token=' + encodeURIComponent(tk) : '');
    }
    if (/^\/storage|^\/sdcard/.test(path)) {
      return '/api/phone/file?path=' + encodeURIComponent(path) +
        (tk ? '&token=' + encodeURIComponent(tk) : '');
    }
    return '/api/fs/download?inline=1&path=' + encodeURIComponent(path) +
      (tk ? '&token=' + encodeURIComponent(tk) : '');
  }
  // 正文里「附件：xxx」那一行由缩略图/文件名代替，别在气泡里重复显示路径
  // 消息正文里「附件：a、b」的路径，电脑端据此渲染缩略图
  // Amoo 带附件时正文尾部是「附件：a、b」，界面要把这一行换成缩略图，不显示路径
  function attachList(body) {
    var t = String(body || '');
    var i = t.indexOf('附件：');
    if (i < 0) return [];
    var line = t.slice(i + 3).split('\n')[0];
    return line.split('、').map(function (x) { return x.trim(); }).filter(function (x) { return !!x; });
  }
  function stripAttachLine(body) {
    var t = String(body || '');
    var i = t.indexOf('附件：');
    if (i < 0) return t;
    var tail = t.slice(i);
    var nl = tail.indexOf('\n');
    return (t.slice(0, i) + (nl >= 0 ? tail.slice(nl + 1) : '')).trim();
  }

  function attachFromText(body) {
    var t = String(body || '');
    var i = t.indexOf('附件：');
    if (i < 0) return '';
    var rest = t.slice(i + 3).split('\n')[0];
    return rest.trim();
  }

  function textOnly(body) {
    var t = String(body || '');
    var i = t.indexOf('附件：');
    if (i >= 0) t = t.slice(0, i);
    var j = t.indexOf('图片直链：');
    if (j >= 0) t = t.slice(0, j);
    return t.replace(/\s+$/, '');
  }

  // 正文里的链接变成可点的：http(s)、带协议的地址，以及 IP:端口/路径、域名这类裸地址
  var URL_RE = /(https?:\/\/[^\s<>"'）)】\]`，。；]+|(?:\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})(?::\d+)?(?:\/[^\s<>"'）)】\]`，。；]*)?|(?:[a-zA-Z0-9-]+\.)+[a-zA-Z]{2,}(?::\d+)?(?:\/[^\s<>"'）)】\]`，。；]*)?)/g;

  function trimUrl(u) {
    var t = String(u || '');
    while (t.length && /[.,;:!?\u3002\uff0c\u3001\uff1b\uff1a\u201d\u2019]/.test(t.charAt(t.length - 1))) {
      t = t.slice(0, -1);
    }
    return t;
  }

  /* ---- 富文本：代码块 / 表格，做成和官方 Amoo 对话一样的卡片 ---- */

  // 复制：先走 execCommand（内嵌浏览器里最稳，clipboard API 在非 https 下会静默失败），
  // 不成功再退回 clipboard API，两条路都走不通才提示用户手动选。
  function copyText(s) {
    var text = String(s == null ? '' : s);
    var done = false;
    try {
      var ta = document.createElement('textarea');
      ta.value = text;
      ta.setAttribute('readonly', '');
      ta.style.position = 'fixed';
      ta.style.top = '-1000px';
      ta.style.left = '0';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      ta.setSelectionRange(0, text.length);
      done = document.execCommand('copy');
      document.body.removeChild(ta);
    } catch (e) {
      done = false;
    }
    if (done) { toast('已复制'); return; }
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(function () { toast('已复制'); },
        function () { toast('复制失败，请手动选中复制'); });
      return;
    }
    toast('复制失败，请手动选中复制');
  }

  // 代码块：顶部语言标签 + 复制按钮，正文带行号，长行横向滚动
  function codeCardHtml(lang, code) {
    var lines = String(code == null ? '' : code).replace(/\s+$/, '').split('\n');
    var body = lines.map(function (l, i) {
      return '<div class="mdline"><span class="mdln">' + (i + 1) + '</span>' +
        '<span class="mdlc">' + (esc(l) || ' ') + '</span></div>';
    }).join('');
    var payload = encodeURIComponent(String(code == null ? '' : code));
    return '<div class="mdcode">' +
      '<div class="mdcodehead"><span class="mdlang">' + esc(lang || 'text') + '</span>' +
      '<button class="mdcopy" data-code="' + payload + '" title="复制">复制</button></div>' +
      '<div class="mdcodebody">' + body + '</div></div>';
  }

  // 表格：第一行表头，第二行是 |---| 分隔线，其余为数据
  function tableHtml(rows) {
    var cells = rows.map(function (r) {
      return r.replace(/^\s*\|/, '').replace(/\|\s*$/, '').split('|').map(function (c) { return c.trim(); });
    });
    if (cells.length < 2) return '';
    var head = cells[0];
    var body = cells.slice(2);
    var h = '<div class="mdtablewrap"><table class="mdtable"><thead><tr>' +
      head.map(function (c) { return '<th>' + esc(c) + '</th>'; }).join('') + '</tr></thead><tbody>';
    body.forEach(function (r) {
      h += '<tr>' + head.map(function (_, i) { return '<td>' + esc(r[i] || '') + '</td>'; }).join('') + '</tr>';
    });
    return h + '</tbody></table></div>';
  }

  // 把一段文本按 ``` 代码块 / | 表格 | 切开，其余部分保持原来的链接识别
  function mdRender(src) {
    var text = String(src == null ? '' : src);
    if (text.indexOf('```') < 0 && text.indexOf('|') < 0) return linkifyHtml(text);
    var lines = text.split('\n');
    var out = '';
    var buf = [];
    function flush() {
      if (!buf.length) return;
      var t = buf.join('\n');
      if (t.trim().length) out += '<div class="mdtext">' + linkifyHtml(t) + '</div>';
      buf = [];
    }
    var i = 0;
    while (i < lines.length) {
      var ln = lines[i];
      var fence = /^\s*```([A-Za-z0-9_+\-]*)\s*$/.exec(ln);
      if (fence) {
        flush();
        var lang = fence[1] || 'text';
        var code = [];
        i++;
        while (i < lines.length && !/^\s*```\s*$/.test(lines[i])) { code.push(lines[i]); i++; }
        if (i < lines.length) i++;
        out += codeCardHtml(lang, code.join('\n'));
        continue;
      }
      if (/^\s*\|/.test(ln) && i + 1 < lines.length && /^\s*\|[\s:|\-]+\|\s*$/.test(lines[i + 1])) {
        flush();
        var rows = [];
        while (i < lines.length && /^\s*\|/.test(lines[i])) { rows.push(lines[i]); i++; }
        var th = tableHtml(rows);
        out += th || ('<div class="mdtext">' + linkifyHtml(rows.join('\n')) + '</div>');
        continue;
      }
      buf.push(ln);
      i++;
    }
    flush();
    return out || linkifyHtml(text);
  }

  function linkifyHtml(s) {
    var raw = String(s || '');
    var out = '';
    var last = 0;
    var m;
    URL_RE.lastIndex = 0;
    while ((m = URL_RE.exec(raw)) !== null) {
      var hit = trimUrl(m[0]);
      if (!hit) continue;
      var start = m.index;
      out += esc(raw.slice(last, start));
      var href = /^https?:\/\//i.test(hit) ? hit : 'http://' + hit;
      out += '<a class="lnk" href="' + esc(href) + '">' + esc(hit) + '</a>';
      last = start + hit.length;
      URL_RE.lastIndex = last;
    }
    out += esc(raw.slice(last));
    return out;
  }

  /* ---- 传输层 v1：结构化附件渲染（图片纯缩略图、文件出图标卡片） ---- */

  // 注意：不能叫 fmtSize，页面别处已有一个同名函数，会互相覆盖
  function sizeText(n) {
    var cfg = (window.LINK2_UI && window.LINK2_UI.size) || {};
    var units = cfg.units || [];
    var sep = cfg.sep === undefined ? ' ' : cfg.sep;
    n = Number(n) || 0;
    if (n <= 0) return cfg.emptyWhenZero === false ? '0' + sep + 'B' : '';
    for (var i = 0; i < units.length; i++) {
      var u = units[i];
      var limit = Number(u.limit) || 0;
      if (limit === 0 || n < limit) {
        var v = n / (Number(u.div) || 1);
        var dec = Number(u.dec) || 0;
        return (dec > 0 ? v.toFixed(dec) : String(Math.round(v))) + sep + u.suffix;
      }
    }
    return String(n);
  }

  // 规则来自 link2/ui.json（经 link2/sync-ui.py 生成），两端共用一份
  function fileIcon(name) {
    var cfg = window.LINK2_UI || {};
    var n = String(name || '').toLowerCase();
    var i = n.lastIndexOf('.');
    var ext = i >= 0 ? n.slice(i + 1) : '';
    var list = cfg.icons || [];
    for (var k = 0; k < list.length; k++) {
      var exts = list[k].ext || [];
      for (var j = 0; j < exts.length; j++) {
        if (exts[j] === ext) return list[k].icon;
      }
    }
    return cfg.fallbackIcon || '\u{1F4CE}';
  }

  function thumbSrc(t) {
    if (!t) return '';
    var i = String(t).indexOf(':');
    if (i < 0) return '';
    return 'data:image/jpeg;ba' + 'se64,' + String(t).slice(i + 1);
  }

  function thumbRatio(t) {
    var m = /^w(\d+)h(\d+):/.exec(String(t || ''));
    if (!m) return 0;
    var w = Number(m[1]), h = Number(m[2]);
    return (w > 0 && h > 0) ? (h / w) : 0;
  }

  // 图片只出缩略图、文件只出图标卡片：正文里不再出现路径和文件名
  function linkFilesHtml(files) {
    var imgs = [], docs = [];
    (files || []).forEach(function (f) {
      if (!f) return;
      if (f.kind === 'image') imgs.push(f); else docs.push(f);
    });
    var h = '';
    if (imgs.length) {
      h += '<div class="l2imgs">' + imgs.map(function (f) {
        var src = thumbSrc(f.thumb);
        var r = thumbRatio(f.thumb);
        var IMG = (window.LINK2_UI && window.LINK2_UI.image) || {};
        var maxW = IMG.pcMaxW || 150, maxH = IMG.pcMaxH || 220, minH = IMG.pcMinH || 60;
        var style = 'width:' + maxW + 'px;height:' + maxW + 'px;';
        if (r > 0) style = 'width:' + maxW + 'px;height:' +
          Math.min(maxH, Math.max(minH, Math.round(maxW * r))) + 'px;';
        var attrs = ' data-hash="' + esc(f.hash || '') + '" data-name="' + esc(f.name || '') + '"';
        if (!src) return '<div class="l2img l2pending" style="' + style + '"' + attrs + '></div>';
        return '<img class="l2img" style="' + style + '" src="' + src + '"' + attrs + ' alt=""/>';
      }).join('') + '</div>';
    }
    if (docs.length) {
      h += '<div class="l2docs">' + docs.map(function (f) {
        return '<div class="l2file"' +
          ' data-hash="' + esc(f.hash || '') + '" data-name="' + esc(f.name || '') + '">' +
          '<span class="l2fico">' + fileIcon(f.name) + '</span>' +
          '<span class="l2fname">' + esc(f.name || '文件') + '</span>' +
          '<span class="l2fsize">' + sizeText(f.size) + '</span></div>';
      }).join('') + '</div>';
    }
    return h;
  }

  function attHtml(file) {
    var parts = String(file || '').split('、').filter(function (x) { return x; });
    return parts.map(function (p) {
      // 没扩展名的也先当图片试一下：加载失败自动退成文件条
      var noExt = !/\.[a-zA-Z0-9]{2,5}$/.test(String(p || ''));
      if (isImgPath(p) || noExt) {
        return '<img class="thumb" src="' + attUrl(p) + '" data-full="' + attUrl(p) +
          '" title="' + esc(attName(p)) + '" onerror="this.style.display=\'none\';' +
          'var d=document.createElement(\'div\');d.className=\'tdfile\';' +
          'd.textContent=\'📎 ' + esc(attName(p)).replace(/'/g, "") + '\';' +
          'this.parentNode.insertBefore(d,this);"/>';
      }
      return '<div class="tdfile">📎 ' + esc(attName(p)) + '</div>';
    }).join('');
  }
  // 取原图：电脑本地有就直接给，没有就向手机要
  function requestLinkMedia(kind, hash, name, ok, fail) {
    if (!hash) { if (fail) fail(); return; }
    var url = '/api/link2/media?kind=' + encodeURIComponent(kind || 'file') +
      '&hash=' + encodeURIComponent(hash || '') +
      '&name=' + encodeURIComponent(name || '') + '&t=' + Date.now();
    fetch(url).then(function (r) {
      if (!r.ok) throw new Error('not-ready');
      return r.blob();
    }).then(function (b) {
      if (ok) ok(URL.createObjectURL(b), b);
    }).catch(function () {
      if (fail) fail(); else toast('手机那边还没传过来，稍等一下再点');
    });
  }

  function showFull(src) {
    var box = document.getElementById('lightbox');
    if (!box) {
      box = document.createElement('div');
      box.id = 'lightbox';
      box.innerHTML = '<img alt=""/>';
      box.addEventListener('click', function () { box.classList.remove('on'); });
      document.body.appendChild(box);
    }
    box.querySelector('img').src = src;
    box.classList.add('on');
  }

  /* 附件 / 图片 */
  function clearAttach() {
    state.attach = [];
    if (taskEls.pending) { taskEls.pending.hidden = true; taskEls.pending.innerHTML = ''; }
  }

  function attachFile(file, isImg) {
    if (!file) return;
    if (!state.attach) state.attach = [];
    var name = file.name || ('附件-' + Date.now() + (isImg ? '.png' : ''));
    // 先传到手机：附件得落在手机那边，Amoo 和手机界面才看得到
    fetch('/api/phone/upload?name=' + encodeURIComponent(name) +
      '&path=' + encodeURIComponent('/storage/emulated/0/StepLink'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: file,
    })
      .then(function (r) { return r.json(); })
      .then(function (j) {
        if (j && j.ok && j.path) {
          state.attach.push(j.path);
          renderAttach();
          toast('已添加 ' + name);
          return;
        }
        // 手机传不过去（不在同一 Wi-Fi）就退回本机保存
        uploadLocal(file, name, isImg);
      })
      .catch(function () { uploadLocal(file, name, isImg); });
  }

  function uploadLocal(file, name, isImg) {
    var dir = isImg ? '图片' : '下载';
    fetch('/api/fs/upload?path=' + encodeURIComponent(dir) + '&name=' + encodeURIComponent(name), {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: file,
    })
      .then(function (r) { return r.json(); })
      .then(function (j) {
        if (!j || !j.ok) { toast((j && j.error) || '上传失败'); return; }
        state.attach.push(j.path);
        renderAttach();
        toast('已加到本机（手机没连上，先存本机）');
      })
      .catch(function () { toast('上传失败'); });
  }

  function renderAttach() {
    if (!taskEls.pending) return;
    var files = state.attach || [];
    if (!files.length) { taskEls.pending.hidden = true; taskEls.pending.innerHTML = ''; return; }
    taskEls.pending.hidden = false;
    taskEls.pending.innerHTML = files.map(function (p, i) {
      var name = attName(p);
      if (isImgPath(p)) {
        return '<div class="tdchip tdchipimg"><img class="thumb" src="' + attUrl(p) + '" data-full="' +
          attUrl(p) + '" title="' + esc(name) + '"/><span data-rmatt="' + i + '">×</span></div>';
      }
      return '<div class="tdchip">📎 ' + esc(name) + '<span data-rmatt="' + i + '">×</span></div>';
    }).join('');
  }

  /* 拖图片/文件进来就能加附件 */
  function bindDrop() {
    var zones = [
      { el: document.querySelector('.taskdetail'), kind: 'task' },
      { el: document.querySelector('#imPanel'), kind: 'im' },
      { el: document.querySelector('#chatPanel'), kind: 'im' }
    ];
    zones.forEach(function (z) {
      if (!z.el || z.el._dropBound) return;
      z.el._dropBound = true;
      var timer = null;
      function hot(on) {
        clearTimeout(timer);
        if (on) z.el.classList.add('drop-hot');
        else timer = setTimeout(function () { z.el.classList.remove('drop-hot'); }, 120);
      }
      z.el.addEventListener('dragover', function (e) {
        if (!e.dataTransfer) return;
        e.preventDefault();
        e.dataTransfer.dropEffect = 'copy';
        hot(true);
      });
      z.el.addEventListener('dragleave', function () { hot(false); });
      z.el.addEventListener('drop', function (e) {
        if (!e.dataTransfer) return;
        e.preventDefault();
        hot(false);
        var files = Array.prototype.slice.call(e.dataTransfer.files || []);
        if (!files.length) return;
        files.forEach(function (f) {
          var isImg = /^image\//.test(f.type || '');
          if (z.kind === 'im' && window.IM && window.IM.sendFileNow) window.IM.sendFileNow(f);
          else attachFile(f, isImg);
        });
        toast('已添加 ' + files.length + ' 个文件');
      });
    });
  }

  /* 直接 Ctrl+V 粘贴剪贴板里的图片或文件 */
  function pasteTarget() {
    var ae = document.activeElement;
    try {
      if (taskEls.input && ae === taskEls.input) return 'task';
      if (ae && ae.closest && ae.closest('#imPanel, #chatPanel')) return 'im';
    } catch (e) {}
    if (state.view === 'tasks' && taskEls.panel && !taskEls.panel.hidden) return 'task';
    if (document.querySelector('.main.im-mode')) return 'im';
    return null;
  }

  function bindPaste() {
    if (window.__pasteBound) return;
    window.__pasteBound = true;
    document.addEventListener('paste', function (e) {
      var cd = e.clipboardData;
      if (!cd) return;
      var files = [];
      var items = cd.items || [];
      for (var i = 0; i < items.length; i++) {
        var it = items[i];
        if (it && it.kind === 'file') {
          var f = it.getAsFile ? it.getAsFile() : null;
          if (f) files.push(f);
        }
      }
      if (!files.length) return;
      var target = pasteTarget();
      if (!target) return;
      e.preventDefault();
      files.forEach(function (f) {
        var isImg = /^image\//.test(f.type || '');
        if (target === 'im' && window.IM && window.IM.sendFileNow) window.IM.sendFileNow(f);
        else {
          // 剪贴板里的图片没有名字，补一个
          if (!f.name) {
            try { f = new File([f], '粘贴-' + Date.now() + (isImg ? '.png' : ''), { type: f.type }); } catch (err) {}
          }
          attachFile(f, isImg);
        }
      });
      toast('已粘贴 ' + files.length + ' 个文件');
    });
  }

  function renderAll() {
    // 首次进入自动选中最近一个会话
    if (!state.peer) {
      var first = peerNames()[0];
      if (first) state.peer = first;
    }
    renderList();
    renderChat();
    renderCapsule();
    renderStatus();
    if (!window.__phInfoTimer) {
      loadPhoneInfo();
      window.__phInfoTimer = setInterval(loadPhoneInfo, 10000);
    }
  }

  /* 外网状态：没填中转就说未配置，填了就按通道通没通显示 */
  function applyWan(j) {
    if (!j) return;
    info = info || {};
    info.relay = j.relay || '';
    info.bridgeOnline = !!j.bridgeOnline;
    if (!j.relay) {
      setPill('wan', '外网：未配置', 'off');
    } else if (j.bridgeOnline) {
      setPill('wan', '外网：已连通', 'ok');
    } else {
      setPill('wan', '外网：未连通', 'warn');
    }
  }
  // 设置页保存后立刻刷新一次，不用等轮询
  window.refreshWan = function () {
    return fetch('/api/info')
      .then(function (r) {
        return r.json();
      })
      .then(function (j) {
        applyWan(j);
      })
      .catch(function () {});
  };

  function tickClock() {
    setInterval(function () {
      window.refreshWan();
    }, 8000);
  }

  function notify(m) {
    if (state.muted) return;
    if (!('Notification' in window)) return;
    if (document.visibilityState === 'visible') return;
    if (Notification.permission === 'granted') {
      var body = m.t === 'file' ? '[文件] ' + m.name : String(m.body || '').slice(0, 60);
      new Notification((m.from ? m.from.name : '新消息'), { body: body, silent: false });
    }
  }

  /* ---------- 事件 ---------- */
  function bind() {
    // 顶栏「退出」：直接结束电脑端进程
    var quitBtn = $('#quitBtn');
    if (quitBtn)
      quitBtn.addEventListener('click', function () {
        if (!confirm('退出电脑端？退出后手机就连不上了。')) return;
        quitBtn.disabled = true;
        quitBtn.textContent = '正在退出…';
        // 服务器会先回包再退出；万一没收到回包也别一直卡在这儿
        setTimeout(function () {
          document.body.innerHTML =
            '<div style="display:flex;height:100vh;align-items:center;justify-content:center;' +
            'flex-direction:column;gap:10px;color:#c8d2e2;font-size:14px;background:#12151b">' +
            '<div style="font-size:16px">电脑端已退出</div>' +
            '<div style="color:#7b8496;font-size:12px">窗口会自动关闭</div></div>';
          try { window.close(); } catch (e) {}
        }, 1500);
        fetch('/api/quit', { method: 'POST', keepalive: true })
          .then(function (r) { return r.json(); })
          .then(function (j) {
            if (j && j.ok === false) {
              quitBtn.disabled = false;
              quitBtn.textContent = '退出';
              toast(j.error || '退出失败');
              return;
            }
            document.body.innerHTML =
              '<div style="display:flex;height:100vh;align-items:center;justify-content:center;' +
              'flex-direction:column;gap:10px;color:#c8d2e2;font-size:14px;background:#12151b">' +
              '<div style="font-size:16px">电脑端已退出</div>' +
              '<div style="color:#7b8496;font-size:12px">窗口会自动关闭</div></div>';
            // 窗口是我们自己拉起来的，进程那边会一起收掉；这里再兜一层
            setTimeout(function () { try { window.close(); } catch (e) {} }, 250);
          })
          .catch(function () { location.reload(); });
      });

    $('#sendBtn').addEventListener('click', send);
    els.input.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.shiftKey) {
        if (window.IM && window.IM.mode === 'im') return; // im.js 处理
        e.preventDefault();
        send();
      }
    });
    els.input.addEventListener('input', function () {
      if (link) link.sendTyping();
    });
    bindGrow(els.input, 36, 260);

    els.msgList.addEventListener('click', function (e) {
      var row = e.target.closest('[data-peer]');
      if (!row) return;
      var name = row.getAttribute('data-peer');
      state.peer = name;
      delete state.unread[name];
      renderAll();
    });

    document.addEventListener('click', function (e) {
      // 代码块右上角的「复制」
      var cp = e.target.closest('.mdcopy');
      if (cp) {
        e.preventDefault(); e.stopPropagation();
        var raw = '';
        try { raw = decodeURIComponent(cp.getAttribute('data-code') || ''); } catch (err) {}
        copyText(raw);
        return;
      }
      var th = e.target.closest('[data-full]');
      if (th) { e.preventDefault(); e.stopPropagation(); showFull(th.getAttribute('data-full')); return; }
      var c = e.target.closest('[data-copy]');
      if (c) {
        navigator.clipboard.writeText(c.getAttribute('data-copy')).then(function () {
          toast('已复制');
        });
      }
      var cp = e.target.closest('[data-peer]');
      if (cp && cp.classList.contains('capitem')) {
        state.peer = cp.getAttribute('data-peer');
        delete state.unread[state.peer];
        renderAll();
      }
    });

    $('#search').addEventListener('input', function (e) {
      state.keyword = e.target.value.trim();
      renderList();
    });

    $$('.chip').forEach(function (chip) {
      chip.addEventListener('click', function () {
        $$('.chip').forEach(function (c) {
          c.classList.remove('on');
        });
        chip.classList.add('on');
        state.filter = chip.getAttribute('data-filter');
        toast('筛选：' + chip.textContent);
      });
    });

    var pf = $('#pickFile');
    if (pf) pf.addEventListener('click', function () {
      $('#fileInput').click();
    });
    $('#fileInput').addEventListener('change', function (e) {
      var f = e.target.files[0];
      if (!f) return;
      if (!state.peer) return toast('先选一个会话');
      link.sendFile(f, function (p) {
        if (p < 0) toast('发送失败');
      });
      e.target.value = '';
    });

    var sc = $('#sendClip');
    if (sc) sc.addEventListener('click', function () {
      navigator.clipboard.readText().then(function (t) {
        if (!t) return toast('剪贴板是空的');
        link.sendMsg(t, 'clip');
        toast('已把电脑剪贴板发过去');
      }).catch(function () {
        toast('浏览器没给剪贴板权限');
      });
    });

    var capToggle = $('#toggleCapsule');
    if (capToggle) capToggle.addEventListener('click', function () {
      if (els.capsule) els.capsule.classList.toggle('hidden');
    });

    $$('[data-focus]').forEach(function (b) {
      b.addEventListener('click', function () {
        var sec = parseInt(b.getAttribute('data-focus'), 10);
        state.muted = true;
        toast('已开启勿扰 ' + (sec / 60) + ' 分钟');
        setTimeout(function () {
          state.muted = false;
          toast('勿扰已结束');
        }, sec * 1000);
      });
    });

    $$('.quick').forEach(function (q) {
      q.addEventListener('click', function () {
        if (!state.peer) return toast('先选一个会话');
        link.sendMsg(q.textContent.trim(), 'text');
      });
    });

    document.addEventListener('click', function (e) {
      var tdev = e.target.closest('[data-tdev]');
      if (tdev) {
        state.activeDevice = tdev.getAttribute('data-tdev');
        state.activeDeviceName = tdev.getAttribute('data-name') || '';
        state.curTask = null;
        renderDevBar();
        loadTasks();
        return;
      }
      var rowTask = e.target.closest('.taskitem[data-tid]');
      var more = e.target.closest('[data-more]');
      if (more) {
        var mt = findTask(more.getAttribute('data-more'));
        if (mt) taskMenu(mt, more);
        return;
      }
      if (rowTask) {
        selectTask(findTask(rowTask.getAttribute('data-tid')));
        return;
      }
      var rmAtt = e.target.closest('[data-rmatt]');
      if (rmAtt) {
        (state.attach || []).splice(Number(rmAtt.getAttribute('data-rmatt')), 1);
        renderAttach();
        return;
      }
      var tick = e.target.closest('[data-toggle]');
      if (tick) {
        var id = tick.getAttribute('data-toggle');
        var st = tick.getAttribute('data-status');
        var next = st === 'done' ? 'pending' : 'done';
        taskApi('/api/tasks/update', { device: state.activeDevice || '', id: id, status: next }).then(function () {
          loadTasks();
        });
        return;
      }
      var start = e.target.closest('[data-start]');
      if (start) {
        taskApi('/api/tasks/update', { device: state.activeDevice || '', id: start.getAttribute('data-start'), status: 'doing' }).then(function () {
          loadTasks();
        });
        return;
      }
      var del = e.target.closest('[data-del-task]');
      if (del) {
        if (!confirm('删掉这条任务？')) return;
        taskApi('/api/tasks/delete', { device: state.activeDevice || '', id: del.getAttribute('data-del-task') }).then(function () {
          toast('已删除');
          loadTasks();
        });
      }
    });

    var tAdd = $('#taskAdd');
    if (tAdd) tAdd.addEventListener('click', taskSend);
    if (taskEls.input) {
      taskEls.input.addEventListener('keydown', function (e) {
        if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); taskSend(); }
      });
      bindGrow(taskEls.input, 36, 220);
    }

    var tFile = $('#taskFilePick');
    var bFile = $('#taskAttach');
    if (bFile && tFile) bFile.addEventListener('click', function () { tFile.click(); });
    if (tFile) tFile.addEventListener('change', function () {
      Array.prototype.slice.call(tFile.files || []).forEach(function (f) {
        attachFile(f, /^image\//.test(f.type || ''));
      });
      tFile.value = '';
    });

    bindDrop();
    bindPaste();

    if (taskEls.tdStart) taskEls.tdStart.addEventListener('click', function () {
      if (!state.curTask) return;
      taskApi('/api/tasks/update', { device: state.activeDevice || '', id: state.curTask, status: 'doing' }).then(loadTasks);
    });
    if (taskEls.tdDone) taskEls.tdDone.addEventListener('click', function () {
      if (!state.curTask) return;
      taskApi('/api/tasks/update', { device: state.activeDevice || '', id: state.curTask, status: 'done' }).then(loadTasks);
    });
    if (taskEls.tdDel) taskEls.tdDel.addEventListener('click', function () {
      if (!state.curTask) return;
      if (!confirm('删掉这条任务？')) return;
      taskApi('/api/tasks/delete', { device: state.activeDevice || '', id: state.curTask }).then(function () {
        state.curTask = null;
        toast('已删除');
        loadTasks();
      });
    });
    var tRefresh = $('#taskRefresh');
    if (tRefresh)
      tRefresh.addEventListener('click', function () {
        if (state.taskLevel === 'devices') loadDevices();
        else loadTasks();
        toast('已刷新');
      });
    var pRefresh = $('#phoneRefresh');
    if (pRefresh)
      pRefresh.addEventListener('click', function () {
        loadPhone();
        toast('已刷新');
      });

    document.addEventListener('click', function (e) {
      var cd = e.target.closest('[data-caldate]');
      if (cd) {
        state.calSel = cd.getAttribute('data-caldate');
        renderCalendar();
        return;
      }
      var cn = e.target.closest('[data-calnav]');
      if (cn) {
        var step = Number(cn.getAttribute('data-calnav')) || 0;
        var ym = (state.calYM || '').split('-');
        var d0 = new Date(Number(ym[0]), Number(ym[1]) - 1 + step, 1);
        state.calYM = d0.getFullYear() + '-' + ('0' + (d0.getMonth() + 1)).slice(-2);
        renderCalendar();
        return;
      }
      var wm = e.target.closest('[data-wxmore]');
      if (wm) {
        var card = wm.closest('.wxcard');
        var cn = card ? card.querySelector('.wxcity').textContent : '';
        openWx15(cn);
        return;
      }
      var wa = e.target.closest('[data-wxadd]');
      if (wa) { openWxAdd(); return; }
      var wd = e.target.closest('[data-wxdel]');
      if (wd) {
        var cname = wd.getAttribute('data-wxdel');
        fetch('/api/phone/weather/city', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ op: 'remove', name: cname }),
        }).then(function () { toast('已移除 ' + cname); loadPhone(); });
        return;
      }
      var ca = e.target.closest('[data-caladd]');
      if (ca) { openCalAdd(); return; }
      var ct = e.target.closest('[data-caltoday]');
      if (ct) {
        var n0 = new Date();
        state.calYM = n0.getFullYear() + '-' + ('0' + (n0.getMonth() + 1)).slice(-2);
        state.calSel = calKey(n0);
        renderCalendar();
        return;
      }
      var pasteBtn = e.target.closest('[data-paste]');
      if (pasteBtn) { e.preventDefault(); e.stopPropagation(); doFsPaste(); return; }
      var dir = e.target.closest('[data-dir]');
      if (dir) {
        phoneState.path = dir.getAttribute('data-dir');
        loadPhone();
        return;
      }
      var file = e.target.closest('[data-file]');
      if (file) {
        var p = file.getAttribute('data-file');
        window.open('/api/phone/file?path=' + encodeURIComponent(p), '_blank');
        toast('开始下载');
      }
    });

    /* 手机文件：右键菜单（下载 / 复制 / 移动 / 删除），复制或移动后在「返回上级」那行右边出现「粘贴」 */
    var fsMenuEl = null;

    function closeFsMenu() {
      if (fsMenuEl && fsMenuEl.parentNode) fsMenuEl.parentNode.removeChild(fsMenuEl);
      fsMenuEl = null;
    }

    // 内嵌浏览器里 window.confirm 未必弹得出来，自己做一个确认条
    function askConfirm(msg) {
      return new Promise(function (resolve) {
        var mask = document.createElement('div');
        mask.className = 'fsmask';
        mask.innerHTML =
          '<div class="fsask"><div class="fsaskmsg"></div>' +
          '<div class="fsaskbtns"><button class="mini" data-ask="0">取消</button>' +
          '<button class="mini danger" data-ask="1">确定</button></div></div>';
        mask.querySelector('.fsaskmsg').textContent = msg;
        mask.addEventListener('click', function (ev) {
          var b = ev.target.closest('[data-ask]');
          if (!b) return;
          if (mask.parentNode) document.body.removeChild(mask);
          resolve(b.getAttribute('data-ask') === '1');
        });
        document.body.appendChild(mask);
      });
    }

    function reloadFiles() {
      loadPhone();
    }

    function fsPost(api, body) {
      return fetch(api, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body || {})
      }).then(function (r) { return r.json(); });
    }

    function doFsPaste() {
      var clip = phoneState.fsClip;
      if (!clip) { toast('先复制或移动一个文件'); return; }
      var to = phoneState.path || '/storage/emulated/0';
      var api = clip.mode === 'move' ? '/api/phone/fs/move' : '/api/phone/fs/copy';
      toast(clip.mode === 'move' ? '正在移动…' : '正在复制…');
      fsPost(api, { from: clip.path, to: to }).then(function (j) {
        if (j && j.ok) {
          toast(clip.mode === 'move' ? '已移动过来' : '已复制过来');
          if (clip.mode === 'move') phoneState.fsClip = null;
          reloadFiles();
        } else {
          toast((j && j.error) || '操作失败');
        }
      }).catch(function () { toast('操作失败'); });
    }

    function fsAct(act, row) {
      var path = row.getAttribute('data-path') || '';
      var name = row.getAttribute('data-name') || '';
      var isDir = row.getAttribute('data-isdir') === '1';
      var dl = row.getAttribute('data-dl') || '';
      if (act === 'download') {
        window.open(dl, '_blank');
        toast(isDir ? '正在打包，稍等一下' : '开始下载');
        return;
      }
      if (act === 'copy' || act === 'move') {
        phoneState.fsClip = { mode: act, path: path, name: name, dir: isDir };
        toast((act === 'copy' ? '已复制' : '已剪切') + '「' + name + '」，进入目标文件夹后点「粘贴」');
        reloadFiles();
        return;
      }
      if (act === 'delete') {
        askConfirm('删除「' + name + '」？' + (isDir ? '文件夹里的东西会一起删掉，' : '') + '删了找不回来。')
          .then(function (yes) {
            if (!yes) return;
            fsPost('/api/phone/fs/delete', { path: path }).then(function (j) {
              if (j && j.ok) {
                toast('已删除');
                if (phoneState.fsClip && phoneState.fsClip.path === path) phoneState.fsClip = null;
                reloadFiles();
              } else {
                toast((j && j.error) || '删除失败');
              }
            }).catch(function () { toast('删除失败'); });
          });
      }
    }

    function openFsMenu(ev, row) {
      closeFsMenu();
      var isDir = row.getAttribute('data-isdir') === '1';
      var menu = document.createElement('div');
      menu.className = 'fsmenu';
      menu.innerHTML =
        '<div class="fsmi" data-fsact="download">' + (isDir ? '下载（打包成 zip）' : '下载') + '</div>' +
        '<div class="fsmi" data-fsact="copy">复制</div>' +
        '<div class="fsmi" data-fsact="move">移动</div>' +
        '<div class="fsmi danger" data-fsact="delete">删除</div>';
      document.body.appendChild(menu);
      var w = menu.offsetWidth, h = menu.offsetHeight;
      var x = Math.min(ev.clientX, (window.innerWidth || 1200) - w - 8);
      var y = Math.min(ev.clientY, (window.innerHeight || 800) - h - 8);
      menu.style.left = Math.max(8, x) + 'px';
      menu.style.top = Math.max(8, y) + 'px';
      menu.addEventListener('click', function (e2) {
        var it = e2.target.closest('[data-fsact]');
        if (!it) return;
        var act = it.getAttribute('data-fsact');
        closeFsMenu();
        fsAct(act, row);
      });
      fsMenuEl = menu;
    }

    document.addEventListener('contextmenu', function (e) {
      var row = e.target.closest && e.target.closest('#phoneList .fitem');
      if (!row || phoneState.tab !== 'files') { closeFsMenu(); return; }
      e.preventDefault();
      e.stopPropagation();
      openFsMenu(e, row);
    });
    document.addEventListener('click', function (e) {
      if (fsMenuEl && !(e.target.closest && e.target.closest('.fsmenu'))) closeFsMenu();
    }, true);
    window.addEventListener('resize', closeFsMenu);

    /* 拖出：把手机里的图片/文件直接拖到电脑桌面 */
    document.addEventListener('dragstart', function (e) {
      var card = e.target.closest && e.target.closest('[data-dl]');
      if (!card || !e.dataTransfer) return;
      var url = location.origin + card.getAttribute('data-dl');
      var name = card.getAttribute('data-name') || 'file';
      var mime = card.getAttribute('data-mime') || 'application/octet-stream';
      try {
        e.dataTransfer.setData('DownloadURL', mime + ':' + name + ':' + url);
        e.dataTransfer.setData('text/uri-list', url);
        e.dataTransfer.setData('text/plain', url);
        e.dataTransfer.effectAllowed = 'copy';
      } catch (err) {}
      var isDir = card.getAttribute('data-isdir') === '1';
      state.dragOut = name + (isDir ? '（文件夹会打包）' : '');
    });

    /* 拖入：从电脑拖文件到手机 */
    var pPanel = $('#phonePanel');
    if (pPanel) {
      ['dragenter', 'dragover'].forEach(function (ev) {
        pPanel.addEventListener(ev, function (e) {
          if (!e.dataTransfer) return;
          var hasFiles = Array.prototype.some.call(e.dataTransfer.types || [], function (t) {
            return t === 'Files';
          });
          if (!hasFiles) return;
          e.preventDefault();
          e.dataTransfer.dropEffect = 'copy';
          pPanel.classList.add('drop-on');
        });
      });
      pPanel.addEventListener('dragleave', function (e) {
        if (e.target === pPanel) pPanel.classList.remove('drop-on');
      });
      pPanel.addEventListener('drop', function (e) {
        if (!e.dataTransfer || !e.dataTransfer.files || !e.dataTransfer.files.length) return;
        e.preventDefault();
        pPanel.classList.remove('drop-on');
        dropToPhone(e.dataTransfer.files);
      });
    }

    var tBack = $('#taskBack');
    if (tBack)
      tBack.addEventListener('click', function () {
        state.activeDevice = '';
        state.activeDeviceName = '';
        loadDevices();
      });
    var tNew = $('#taskNew');
    if (tNew)
      tNew.addEventListener('click', function () {
        var i = $('#taskInput');
        if (i) i.focus();
      });

    $$('#quickAgent .cmd').forEach(function (c) {
      c.addEventListener('click', function () {
        if (!link || !link.self) return toast('还没连上电脑');
        state.peer = 'Amoo';
        renderAll();
        link.sendAgent(c.textContent.trim());
      });
    });

    $$('.navitem').forEach(function (n) {
      n.addEventListener('click', function () {
        var nav = n.getAttribute('data-nav');
        // 离开首页视图（消息/聊天/设置等面板是整块覆盖的，得先把首页关掉）
        if (nav !== 'home') {
          var mn0 = document.querySelector('.main');
          if (mn0) mn0.classList.remove('home-mode');
          if (taskEls.panel) taskEls.panel.hidden = true;
          if (phoneEls.panel) phoneEls.panel.hidden = true;
          if (mn0) mn0.classList.remove('studio-mode');
          studioHide();
          var spx = document.getElementById('studioPanel');
          if (spx) spx.hidden = true;
        }
        if (nav === 'home') {
          $$('.navitem').forEach(function (x) { x.classList.remove('active'); });
          n.classList.add('active');
          showView('home');
          return;
        }
        if (nav === 'studio') {
          $$('.navitem').forEach(function (x) { x.classList.remove('active'); });
          n.classList.add('active');
          if (phoneEls.panel) phoneEls.panel.hidden = true;
          if (taskEls.panel) taskEls.panel.hidden = true;
          showView('studio');
          return;
        }
        if (nav === 'tasks') {
          $$('.navitem').forEach(function (x) {
            x.classList.remove('active');
          });
          n.classList.add('active');
          showView('tasks');
          return;
        }
        if (nav === 'brain') {
          $$('.navitem').forEach(function (x) {
            x.classList.remove('active');
          });
          n.classList.add('active');
          if (window.Brain && window.Brain.open) window.Brain.open();
          return;
        }
        if (nav === 'term') {
          $$('.navitem').forEach(function (x) {
            x.classList.remove('active');
          });
          n.classList.add('active');
          if (window.Term && window.Term.open) window.Term.open();
          return;
        }
        if (nav === 'settings') {
          $$('.navitem').forEach(function (x) {
            x.classList.remove('active');
          });
          n.classList.add('active');
          if (window.Settings && window.Settings.open) window.Settings.open();
          return;
        }
        if (nav === 'notify') {
          $$('.navitem').forEach(function (x) {
            x.classList.remove('active');
          });
          n.classList.add('active');
          if (window.Msg && window.Msg.open) window.Msg.open();
          return;
        }
        if (nav === 'im') {
          $$('.navitem').forEach(function (x) {
            x.classList.remove('active');
          });
          n.classList.add('active');
          if (window.IM && window.IM.open) window.IM.open();
          return;
        }
        if (nav === 'chat') {
          $$('.navitem').forEach(function (x) {
            x.classList.remove('active');
          });
          n.classList.add('active');
          showView('chat');
          return;
        }
        if (PHONE_TABS[nav]) {
          $$('.navitem').forEach(function (x) {
            x.classList.remove('active');
          });
          n.classList.add('active');
          showView(nav);
          return;
        }
        if (nav === 'amoo') {
          state.peer = 'Amoo';
          delete state.unread['Amoo'];
          $$('.navitem').forEach(function (x) {
            x.classList.remove('active');
          });
          n.classList.add('active');
          renderAll();
          els.input.focus();
          return;
        }
        if (n.classList.contains('soon')) {
          toast(n.getAttribute('data-label') + ' 模块下一版接入');
          return;
        }
        $$('.navitem').forEach(function (x) {
          x.classList.remove('active');
        });
        n.classList.add('active');
      });
    });
  }

  function send() {
    // 聊天与传输由 im.js 接管发送
    if (window.IM && window.IM.mode === 'im' && window.IM.send) { window.IM.send(); return; }
    var v = els.input.value.trim();
    if (!v) return;
    if (!state.peer) return toast('先选一个会话');
    if (state.peer === 'Amoo') {
      var text = state.ctxTask ? '继续任务「' + state.ctxTask + '」：' + v : v;
      state.ctxTask = null;
      if (els.input) els.input.placeholder = '给 Amoo 说点什么…';
      link.sendAgent(text);
    }
    else link.sendMsg(v, 'text');
    els.input.value = '';
    growOf(els.input, 36, 260);
  }

  function bindHome() {
    if (homeEls.refresh) homeEls.refresh.addEventListener('click', loadHome);
    if (homeEls.more) homeEls.more.addEventListener('click', function () {
      $$('.navitem').forEach(function (x) { x.classList.remove('active'); });
      var tn = document.querySelector('.navitem[data-nav="tasks"]');
      if (tn) tn.classList.add('active');
      showView('tasks');
    });
    $$('.hact').forEach(function (b) {
      b.addEventListener('click', function () {
        var go = b.getAttribute('data-go');
        var nav = document.querySelector('.navitem[data-nav="' + go + '"]');
        if (nav) { nav.click(); return; }
        if (go === 'term' && window.Term && window.Term.open) window.Term.open();
      });
    });
  }

  document.addEventListener('DOMContentLoaded', function () {
    bind();
    bindHome();
    boot();
    if ('Notification' in window && Notification.permission === 'default') {
      Notification.requestPermission();
    }
  });
})();
