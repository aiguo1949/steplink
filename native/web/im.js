/* 聊天与传输：左侧一条公共聊天 + 在线设备，右侧是聊天窗口 */
(function () {
  var $ = function (s, r) { return (r || document).querySelector(s); };
  var $$ = function (s, r) { return Array.prototype.slice.call((r || document).querySelectorAll(s)); };

  var URL_RE = /(https?:\/\/[^\s<>"'）)】\]`，。；]+|(?:\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})(?::\d+)?(?:\/[^\s<>"'）)】\]`，。；]*)?|(?:[a-zA-Z0-9-]+\.)+[a-zA-Z]{2,}(?::\d+)?(?:\/[^\s<>"'）)】\]`，。；]*)?)/g;
  function trimUrl(u) {
    var t = String(u || '');
    while (t.length && /[.,;:!?\u3002\uff0c\u3001\uff1b\uff1a\u201d\u2019]/.test(t.charAt(t.length - 1))) t = t.slice(0, -1);
    return t;
  }
  function linkifyHtml(s) {
    var raw = String(s || ''), out = '', last = 0, m;
    URL_RE.lastIndex = 0;
    while ((m = URL_RE.exec(raw)) !== null) {
      var hit = trimUrl(m[0]);
      if (!hit) continue;
      out += esc(raw.slice(last, m.index));
      var href = /^https?:\/\//i.test(hit) ? hit : 'http://' + hit;
      out += '<a class="lnk" href="' + esc(href) + '">' + esc(hit) + '</a>';
      last = m.index + hit.length;
      URL_RE.lastIndex = last;
    }
    out += esc(raw.slice(last));
    return out;
  }

  var IMG_URL_RE = /(https?:\/\/[^\s<>"'）)】\]`，。；]+\.(?:png|jpe?g|gif|webp|bmp)(?:\?[^\s<>"'）)】\]`，。；]*)?)/gi;
  function webImgHtml(text) {
    var raw = String(text || ''), out = [], seen = {}, m;
    IMG_URL_RE.lastIndex = 0;
    while ((m = IMG_URL_RE.exec(raw)) !== null) {
      var u = (m[1] || m[0]).replace(/[.,;:!?。，；：、）)】」]+$/, '');
      if (!u || seen[u]) continue;
      seen[u] = 1;
      out.push('<img class="thumb" src="' + esc(u) + '" data-full="' + esc(u) + '" onerror="this.style.display=\'none\'"/>');
      if (out.length >= 4) break;
    }
    return out.length ? '<div class="thumbrow">' + out.join('') + '</div>' : '';
  }

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function timeStr(ts) {
    if (!ts) return '';
    var d = new Date(Number(ts)), n = new Date();
    var hm = ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
    if (d.toDateString() === n.toDateString()) return hm;
    return (d.getMonth() + 1) + '-' + ('0' + d.getDate()).slice(-2) + ' ' + hm;
  }
  function bytes(n) {
    n = Number(n || 0);
    if (n > 1048576) return (n / 1048576).toFixed(1) + ' MB';
    if (n > 1024) return Math.round(n / 1024) + ' KB';
    return n + ' B';
  }
  function api(u) { return fetch(u).then(function (r) { return r.json(); }); }

  var IM = {
    peer: null,        // 'public' | 设备 id
    peerName: '',
    msgs: [],          // 公共流
    dm: {},            // peerId -> []
    devices: [],
    self: {},
    images: {},
    ready: false,
    opened: false
  };
  window.IM = IM;

  function selfId() {
    if (IM.self && IM.self.id) return IM.self.id;
    var l = window.SL && window.SL.link;
    return (l && l.self && l.self.id) || '';
  }

  /* ---------------- 数据 ---------------- */

  function chatOnly(list) {
    // 任务详情里的对话不归聊天区
    return (list || []).filter(function (m) { return !(m && m.task); });
  }

  IM.reload = function () {
    api('/api/history?channel=public').then(function (j) {
      if (j && j.ok) IM.msgs = chatOnly(j.messages);
      if (IM.peer && IM.peer !== 'public') return loadDM(IM.peer);
      render();
    }).catch(function () { render(); });
  };

  function loadDM(peerId) {
    return api('/api/history?channel=dm&self=' + encodeURIComponent(selfId()) +
      '&peer=' + encodeURIComponent(peerId)).then(function (j) {
      if (j && j.ok) IM.dm[peerId] = chatOnly(j.messages);
      render();
    }).catch(function () { render(); });
  }
  IM.loadDM = loadDM;

  IM.onMessage = function (m) {
    if (!m || (m.t !== 'msg' && m.t !== 'file')) return;
    if (m.task) return;   // 任务面板的对话，聊天不掺和
    if (m.t === 'file' && m.phase && m.phase !== 'begin') return;
    if (m.to) {
      var me = selfId();
      var other = m.to === me ? (m.from && m.from.id) : m.to;
      // 自己发出去的那条：界面里用的是设备表 id，别归档到另一条会话去
      if (m.from && m.from.id === me && m.toDevice) other = m.toDevice;
      if (!other) return;
      var list = IM.dm[other] || (IM.dm[other] = []);
      if (!list.some(function (x) { return x.id === m.id; })) list.push(m);
    } else {
      if (!IM.msgs.some(function (x) { return x.id === m.id; })) IM.msgs.push(m);
    }
    if (IM.opened) render();
  };

  IM.onFileDone = function (d) {
    try {
      if (!/^image\//.test((d.meta && d.meta.mime) || '')) return;
      IM.images[d.meta.id] = URL.createObjectURL(d.blob);
      if (IM.opened) render();
    } catch (e) {}
  };

  // 直接问服务端要设备表：内外网已合并、同名的只留一条，比房间广播靠谱
  IM.loadDevices = function () {
    return api('/api/devices?ts=' + Date.now()).then(function (j) {
      if (!j || !j.ok) return;
      var list = (j.devices || []).map(function (d) {
        return {
          id: d.id, name: d.name,
          role: d.role === 'phone' ? 'phone' : (d.role === 'self' ? 'self' : 'desktop'),
          // online 是「能不能直连读任务」，room 才是「在这里能聊天」；私聊只要 room 就够
          online: d.online !== false || d.room === true
        };
      });
      IM.devices = list;
      var mine = (j.devices || []).filter(function (d) { return d.role === 'self'; })[0];
      if (mine) IM.self = { id: mine.id, name: mine.name, role: 'desktop' };
      // 只有设备表真变了才重绘，否则每 5 秒重建一次对话区，看起来一直在闪
      var sig = list.map(function (d) {
        return (d.id || '') + '|' + (d.name || '') + '|' + (d.online ? 1 : 0);
      }).join(',');
      if (sig === IM._devSig) return;
      IM._devSig = sig;
      if (IM.opened) render();
    }).catch(function () {});
  };

  IM.onDevices = function (list, self) {
    var next = list || [];
    var sig = next.map(function (d) {
      return (d && d.id || '') + '|' + (d && d.name || '') + '|' + (d && d.online ? 1 : 0);
    }).join(',');
    IM.devices = next;
    if (self) IM.self = self;
    if (sig === IM._devSig) return;
    IM._devSig = sig;
    if (IM.opened) render();
  };

  /* ---------------- 渲染 ---------------- */

  // 公共聊天之外要显示的设备：手机 + 其它在线电脑，同一个设备只留一条
  function devicesOnline() {
    var me = selfId();
    var myName = String((IM.self && IM.self.name) || '').trim().toLowerCase();
    var seen = {};
    var out = [];
    (IM.devices || []).forEach(function (d) {
      if (!d || d.online === false) return;
      if (d.id && d.id === me) return;                       // 自己
      var name = String(d.name || d.id || '').trim();
      if (!name) return;
      var key = name.toLowerCase();
      // 本机的外网通道（bridge）名字和本机一样，不重复列
      if (myName && key === myName) return;
      if (seen[key]) return;
      seen[key] = true;
      out.push({ id: d.id || name, name: name, role: d.role === 'phone' ? 'phone' : 'desktop' });
    });
    // 手机排前面，其它电脑按名字
    out.sort(function (a, b) {
      if ((a.role === 'phone') !== (b.role === 'phone')) return a.role === 'phone' ? -1 : 1;
      return a.name.localeCompare(b.name, 'zh');
    });
    return out;
  }

  function row(active, avatar, title, sub, ts, badge, attr) {
    return '<div class="mrow' + (active ? ' on' : '') + '" ' + (attr || '') + '>' +
      '<div class="mava">' + esc(avatar) + '</div>' +
      '<div class="mbinfo"><div class="mtop"><span class="mname">' + esc(title) + '</span>' +
      '<span class="mtime">' + (ts ? timeStr(ts) : '') + '</span></div>' +
      '<div class="mprev">' + esc(sub) + '</div></div>' +
      (badge ? '<span class="mbadge">' + badge + '</span>' : '') + '</div>';
  }

  function lastOf(peerId) {
    var list = peerId === 'public' ? (IM.msgs || []).filter(function (m) { return m.kind !== 'notice'; })
      : (IM.dm[peerId] || []);
    return list[list.length - 1];
  }

  function preview(m) {
    if (!m) return '还没有消息';
    if (m.t === 'file') return /^image\//.test(m.mime || '') ? '[图片] ' + (m.name || '') : '[文件] ' + (m.name || '');
    return toText(m.body).slice(0, 40);   // 列表预览也别露出手机路径
  }

  function attSrc(p) {
    var tk = '';
    try { tk = localStorage.getItem('token') || ''; } catch (e) {}
    var q = tk ? '&token=' + encodeURIComponent(tk) : '';
    if (/^\/storage|^\/sdcard/.test(p)) return '/api/phone/file?path=' + encodeURIComponent(p) + q;
    return '/api/fs/download?inline=1&path=' + encodeURIComponent(p) + q;
  }

  // 气泡里只留真正的文字：附件行和直链行都剥掉，图片那部分交给缩略图
  function toText(body) {
    var t = String(body || '');
    var i = t.indexOf('附件：');
    if (i >= 0) t = t.slice(0, i);
    var j = t.indexOf('图片直链：');
    if (j >= 0) t = t.slice(0, j);
    return t.replace(/\s+$/, '');
  }

  function attachImgsHtml(text) {
    var raw = String(text || '');
    var i = raw.indexOf('附件：');
    if (i < 0) return '';
    var line = raw.slice(i + 3).split('\n')[0];
    var paths = line.split('、').map(function (x) { return x.trim(); }).filter(Boolean);
    // 没扩展名的也当图片试，加载失败由 onerror 兜底
    var imgs = paths.filter(function (p) {
      return /\.(png|jpe?g|gif|webp|bmp|heic|heif|avif|svg|ico|tiff?)$/i.test(p) || !/\.[a-zA-Z0-9]{2,5}$/.test(p);
    });
    var files = paths.filter(function (p) {
      return imgs.indexOf(p) < 0;
    });
    var html = '';
    if (imgs.length) {
      html += '<div class="thumbrow">' + imgs.slice(0, 4).map(function (p) {
        var src = (IM.images && IM.images[p]) || attSrc(p);
        return '<img class="thumb" src="' + esc(src) + '" data-full="' + esc(src) + '"' +
          ' onerror="this.style.display=\'none\'"/>';
      }).join('') + '</div>';
    }
    if (files.length) {
      html += files.map(function (p) {
        var name = String(p).split(/[\\/]/).pop();
        return '<div class="tdchip" style="margin-top:6px">📎 ' + esc(name) + '</div>';
      }).join('');
    }
    return html;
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

  function bubble(m, mine) {
    var t = timeStr(m.ts);
    var who = !mine && IM.peer === 'public' && m.from ? String(m.from.name || '') : '';
    if (m.t === 'file') {
      var img = /^image\//.test(m.mime || '') ? IM.images[m.id] : null;
      if (img) {
        return '<div class="bubble ' + (mine ? 'me' : 'them') + ' imgbubble" data-copy="' + esc(m.name || '') + '">' +
          (who ? '<div class="bwho">' + esc(who) + '</div>' : '') +
          '<img class="bimg thumb" src="' + img + '" data-full="' + img + '"' +
          ' onerror="var d=document.createElement(\'div\');d.className=\'fname\';d.textContent=\'📎 图片打不开\';this.parentNode.insertBefore(d,this);this.style.display=\'none\'"/>' +
          '<div class="ftime">' + t + '</div></div>';
      }
      return '<div class="bubble ' + (mine ? 'me' : 'them') + ' filebubble" data-fid="' + esc(m.id) +
        '" data-copy="' + esc(m.name || '') + '">' + (who ? '<div class="bwho">' + esc(who) + '</div>' : '') +
        '<div class="fname">' + esc(m.name || '文件') + '</div>' +
        '<div class="fmeta">' + bytes(m.size) + ' · <span class="fpct">' + (mine ? '已发送' : '接收中') + '</span></div>' +
        '<div class="ftrack"><div class="fprog"></div></div><div class="ftime">' + t + '</div></div>';
    }
    return '<div class="bubble ' + (mine ? 'me' : 'them') + '" data-copy="' + esc(toText(m.body)) + '">' +
      (who ? '<div class="bwho">' + esc(who) + '</div>' : '') +
      '<div>' + linkifyHtml(toText(m.body)) + attachImgsHtml(m.body) + webImgHtml(toText(m.body)) + '</div><div class="ftime">' + t + '</div></div>';
  }

  var EMOJI = ('😀 😃 😄 😁 😊 🙂 😉 😍 🥰 😘 😜 🤪 😎 🤔 🤨 😮 😴 😢 😭 😤 ' +
    '😡 🥺 😱 🤯 🤗 🤝 👍 👎 👏 🙏 💪 👌 ✌️ 🤞 👋 🤙 💐 🌹 🎉 🎁 ❤️ 💔 🔥 ⭐ ' +
    '🌙 ☀️ 🌈 ✅ ❌ ⏰ 📌 📎 📷 🎵 🍀 🍺 ☕ 🍜 🍎 🐶 🐱 💤 💯 🆗 🚀').split(' ');

  function toolBar() {
    // 表情面板放在四个图标上面
    var emojiBox = IM.emojiOpen ? '<div class="emojibox" id="emojiBox">' + EMOJI.map(function (e) {
      return '<span class="emoji" data-emoji="' + e + '">' + e + '</span>';
    }).join('') + '</div>' : '';
    return emojiBox + '<div class="imtools">' +
      tool('image', '发图', '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6"><rect x="3" y="4" width="18" height="16" rx="3"/><circle cx="8.5" cy="9.5" r="1.6"/><path d="M21 16l-5-5-7 7"/></svg>') +
      tool('file', '发文件', '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6"><path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8z"/><path d="M14 3v5h5"/></svg>') +
      tool('emoji', '表情', '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="12" cy="12" r="9"/><path d="M8.5 14.5a4.5 4.5 0 0 0 7 0"/><circle cx="9" cy="10" r="1"/><circle cx="15" cy="10" r="1"/></svg>') +
      tool('shot', '截图', '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6"><path d="M3 8V6a2 2 0 0 1 2-2h2M21 8V6a2 2 0 0 0-2-2h-2M3 16v2a2 2 0 0 0 2 2h2M21 16v2a2 2 0 0 1-2 2h-2"/><rect x="7" y="7" width="10" height="10" rx="2"/></svg>') +
      '</div>';
  }

  function tool(key, title, icon) {
    return '<button class="imtool" data-tool="' + key + '" title="' + title + '">' + icon + '</button>';
  }

  function render(force) {
    var head = $('#imHead');
    var body = $('#imBody');
    if (!head || !body) return;
    // 正在打字（含中文输入法拼写）就别整块重绘，否则字会被刷掉
    var live = document.getElementById('imInput');
    var typing = live && (document.activeElement === live) && (IM._composing || String(live.value || '').length > 0);
    if (typing && !force) { IM._pending = true; return; }
    // 重绘前记住输入内容和聊天滚动位置，重绘后原样还原
    var keep = {
      val: live ? live.value : '',
      focused: live && document.activeElement === live,
      start: live && live.selectionStart,
      end: live && live.selectionEnd,
      scroll: 0,
      atBottom: true
    };
    var oldChat = document.getElementById('imChat');
    if (oldChat) {
      keep.scroll = oldChat.scrollTop;
      keep.atBottom = oldChat.scrollHeight - oldChat.scrollTop - oldChat.clientHeight < 40;
    }
    var devs = devicesOnline();
    var s = selfId();
    var online = devs.length;

    head.innerHTML =
      '<div class="mhead-left"><div class="mtitle">聊天与传输</div>' +
      '<div class="msub">公共聊天 1 个 · 在线设备 ' + online + ' 台</div></div>' +
      '<div class="mhead-right">' +
      '<button class="ghost" id="imRefresh">刷新</button></div>';

    var side = '';
    side += row(IM.peer === 'public', '公', '公共聊天', preview(lastOf('public')),
      (lastOf('public') || {}).ts, '', 'data-peer="public"');
    if (!devs.length) {
      side += '<div class="mempty">还没有其它设备上线</div>';
    } else {
      devs.forEach(function (d) {
        var last = lastOf(d.id);
        side += row(IM.peer === d.id, (d.name || '·').slice(0, 1), d.name || d.id,
          last ? preview(last) : '在线 · 点这里私聊', last ? last.ts : 0, '',
          'data-peer="' + esc(d.id) + '" data-name="' + esc(d.name || d.id) + '"');
      });
    }

    var list = [];
    var title = '公共聊天';
    var sub = '所有连上来的设备都在这条流里';
    if (IM.peer === 'public' || !IM.peer) {
      list = (IM.msgs || []).filter(function (m) { return m.kind !== 'notice'; });
    } else {
      var dev = devs.filter(function (d) { return d.id === IM.peer; })[0];
      title = (dev && dev.name) || IM.peerName || '私聊';
      sub = dev ? '在线 · 只有你们两个人看得到' : '对方已离线 · 上线后能看到';
      list = IM.dm[IM.peer] || [];
    }

    var chatHtml = list.length
      ? list.map(function (m) { return bubble(m, m.from && m.from.id === s); }).join('')
      : '<div class="mempty big">还没有消息，说句话试试</div>';

    body.innerHTML =
      '<div class="mlist"><div class="mcount">会话</div><div class="mrows">' + side + '</div></div>' +
      '<div class="mdetail">' +
      '<div class="mchathead"><div><div class="mchatname">' + esc(title) + '</div>' +
      '<div class="mchatsub">' + esc(sub) + '</div></div></div>' +
      '<div class="mchat" id="imChat">' + chatHtml + '</div>' +
      toolBar() +
      '<div class="mcomposer"><div class="imattach" id="imAttach" hidden></div>' +
      '<div class="imcomposerrow"><textarea id="imInput" rows="1" placeholder="输入消息，回车发送"></textarea>' +
      '<button class="primary" id="imSend">发送</button></div></div>' +
      '</div>';

    var chat = $('#imChat');
    if (chat) chat.scrollTop = keep.atBottom ? chat.scrollHeight : keep.scroll;
    renderPending();

    var now = document.getElementById('imInput');
    if (now) {
      if (keep.val) now.value = keep.val;
      growIm(now);
      if (keep.focused) {
        now.focus();
        try {
          if (keep.start != null && keep.end != null) now.setSelectionRange(keep.start, keep.end);
        } catch (e) {}
      }
    }
    IM._pending = false;
  }
  IM.render = render;

  /* ---------------- 发送 ---------------- */

  // 私聊对象的名字：设备表里的 id 可能和房间里的 id 不同，带个名字过去。
  function peerNameOf(id) {
    if (!id || id === 'public') return '';
    var d = (IM.devices || []).filter(function (x) { return x.id === id; })[0];
    if (d) return d.name || '';
    if (id === IM.peer && IM.peerName) return IM.peerName;
    return '';
  }

  var pendingFiles = [];

  function attNameOf(p) { return String(p || '').split(/[\\/]/).pop(); }

  function renderPending() {
    var box = document.getElementById('imAttach');
    if (!box) return;
    if (!pendingFiles.length) { box.innerHTML = ''; box.hidden = true; return; }
    box.hidden = false;
    box.innerHTML = pendingFiles.map(function (it, i) {
      var isImg = /\.(png|jpe?g|gif|webp|bmp)$/i.test(it.path || '');
      var thumb = isImg
        ? '<img class="thumb" src="' + esc(attSrc(it.path)) + '" data-full="' + esc(attSrc(it.path)) + '"/>'
        : '📎';
      return '<div class="imchip">' + thumb + '<span class="imchipname">' + esc(it.name) + '</span>' +
        '<span class="imchipx" data-rmp="' + i + '">×</span></div>';
    }).join('');
  }

  function uploadToPhone(file) {
    var name = file.name || ('附件-' + Date.now());
    return fetch('/api/phone/upload?name=' + encodeURIComponent(name) +
      '&path=' + encodeURIComponent('/storage/emulated/0/StepLink'), {
      method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: file,
    }).then(function (r) { return r.json(); }).then(function (j) {
      if (j && j.ok && j.path) return { name: name, path: j.path };
      // 手机传不过去就存本机
      return fetch('/api/fs/upload?path=' + encodeURIComponent(/^image\//.test(file.type || '') ? '图片' : '下载') +
        '&name=' + encodeURIComponent(name), {
        method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: file,
      }).then(function (r) { return r.json(); }).then(function (k) {
        if (k && k.ok) return { name: name, path: k.path };
        return null;
      });
    }).catch(function () { return null; });
  }

  // 拖进来 / 粘贴 / 选文件：只当附件，按「发送」才真正发出去
  IM.addFiles = function (list) {
    var arr = Array.prototype.slice.call(list || []);
    if (!arr.length) return;
    arr.forEach(function (f) {
      if (!f.name) {
        try {
          var isImg = /^image\//.test(f.type || '');
          f = new File([f], '粘贴-' + Date.now() + (isImg ? '.png' : ''), { type: f.type });
        } catch (e) {}
      }
      uploadToPhone(f).then(function (it) {
        if (!it) { if (window.SL && SL.toast) SL.toast('附件上传失败'); return; }
        pendingFiles.push(it);
        renderPending();
      });
    });
    if (window.SL && SL.toast) SL.toast('已添加 ' + arr.length + ' 个附件，按发送才发出');
  };

  function send() {
    var input = $('#imInput');
    var v = input ? input.value.trim() : '';
    if (!v && !pendingFiles.length) return;
    var link = window.SL && window.SL.link;
    if (!link) return;
    var to = IM.peer && IM.peer !== 'public' ? IM.peer : '';
    if (v) link.sendMsg(v, 'text', to, to ? peerNameOf(to) : '');
    var files = pendingFiles.slice();
    pendingFiles = [];
    renderPending();
    files.forEach(function (it) { link.sendMsg('附件：' + it.path, 'text', to, to ? peerNameOf(to) : ''); });
    if (input) input.value = '';
    setTimeout(function () {
      if (IM.peer !== 'public') loadDM(IM.peer); else IM.reload();
    }, 120);
  }

  function sendFile(file) {
    var link = window.SL && window.SL.link;
    if (!link) return;
    var isImg = /^image\//.test(file.type || '');
    var to = IM.peer && IM.peer !== 'public' ? IM.peer : '';
    // 直接传输：图片和文件都先把字节推到手机（内网直连、外网走中转），
    // 再用「附件：手机路径」发一条文本过去，两端都能按路径取回来。
    var name = file.name || ((isImg ? '图片-' : '文件-') + Date.now());
    fetch('/api/phone/upload?name=' + encodeURIComponent(name) +
      '&path=' + encodeURIComponent('/storage/emulated/0/StepLink'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: file,
    }).then(function (r) { return r.json(); }).then(function (j) {
      if (!j || !j.ok || !j.path) { sendFileRaw(file, link, to); return; }
      link.sendMsg('附件：' + j.path, 'text', to, to ? peerNameOf(to) : '');
      IM.images[j.path] = URL.createObjectURL(file);
      var target = to ? (IM.dm[to] || (IM.dm[to] = [])) : IM.msgs;
      target.push({
        t: 'msg', body: '附件：' + j.path, ts: Date.now(), to: to || undefined,
        from: { id: selfId(), name: (IM.self && IM.self.name) || '我', role: 'desktop' },
      });
      render();
      toast('已发送 ' + name);
    }).catch(function () { sendFileRaw(file, link, to); });
  }

  function sendFileRaw(file, link, to) {
    var isImg = /^image\//.test(file.type || '');
    var fid = link.sendFile(file, function (p) { if (p < 0) toast('发送失败'); }, to, to ? peerNameOf(to) : '');
    if (isImg) IM.images[fid] = URL.createObjectURL(file);
    var target = to ? (IM.dm[to] || (IM.dm[to] = [])) : IM.msgs;
    if (!target.some(function (m) { return m.id === fid; })) {
      target.push({
        t: 'file', id: fid, ts: Date.now(), name: file.name, size: file.size,
        mime: file.type, to: to || undefined,
        from: { id: selfId(), name: (IM.self && IM.self.name) || '我', role: 'desktop' }
      });
    }
    render();
    toast('已发送 ' + file.name);
  }

  // 拖进来的文件先挂成待发送附件
  IM.sendFileNow = function (file) {
    if (!file) return;
    IM.addFiles([file]);
  };

  function pick(isImg) {
    var inp = document.createElement('input');
    inp.type = 'file';
    if (isImg) inp.accept = 'image/*';
    inp.style.display = 'none';
    document.body.appendChild(inp);
    inp.addEventListener('change', function () {
      var f = inp.files && inp.files[0];
      document.body.removeChild(inp);
      if (f) IM.addFiles([f]);
    });
    inp.click();
  }

  // 截图：走浏览器的屏幕捕获，用户选中窗口或屏幕后抓一帧发出去
  function shot() {
    if (!navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) {
      toast('这台电脑的浏览器不支持截图，请用发图');
      return;
    }
    navigator.mediaDevices.getDisplayMedia({ video: true, audio: false }).then(function (stream) {
      var track = stream.getVideoTracks()[0];
      var video = document.createElement('video');
      video.srcObject = stream;
      video.muted = true;
      return video.play().then(function () {
        return new Promise(function (resolve) {
          setTimeout(function () {
            var c = document.createElement('canvas');
            c.width = video.videoWidth || 1280;
            c.height = video.videoHeight || 720;
            c.getContext('2d').drawImage(video, 0, 0, c.width, c.height);
            track.stop();
            c.toBlob(function (blob) {
              resolve(blob ? new File([blob], 'screenshot-' + Date.now() + '.png', { type: 'image/png' }) : null);
            }, 'image/png');
          }, 350);
        });
      });
    }).then(function (file) {
      if (file) { sendFile(file); toast('截图已发送'); }
    }).catch(function () {
      toast('没有取得屏幕权限，截图取消');
    });
  }

  /* ---------------- 交互 ---------------- */

  var menu = null;
  function closeMenu() {
    if (menu && menu.parentNode) menu.parentNode.removeChild(menu);
    menu = null;
  }
  function openMenu(x, y, text, extra) {
    closeMenu();
    menu = document.createElement('div');
    menu.className = 'ctxmenu';
    menu.style.left = x + 'px';
    menu.style.top = y + 'px';
    var items = [{ label: '复制', run: function () { copy(text); } }].concat(extra || []);
    menu.innerHTML = items.map(function (it, i) {
      return '<div class="ctxitem" data-i="' + i + '">' + esc(it.label) + '</div>';
    }).join('');
    document.body.appendChild(menu);
    menu.addEventListener('click', function (e) {
      var it = e.target.closest('.ctxitem');
      if (!it) return;
      var i = Number(it.getAttribute('data-i'));
      closeMenu();
      try { items[i].run(); } catch (err) {}
    });
  }
  function copy(t) {
    if (!t) return;
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(t).then(function () { toast('已复制'); }, function () { fb(t); });
    } else fb(t);
  }
  function fb(t) {
    var a = document.createElement('textarea');
    a.value = t; document.body.appendChild(a); a.select();
    try { document.execCommand('copy'); toast('已复制'); } catch (e) {}
    document.body.removeChild(a);
  }

  IM.open = function (peer) {
    IM.opened = true;
    IM.peer = peer || IM.peer || 'public';
    if (window.SL && window.SL.showIm) window.SL.showIm();
    render();
    IM.reload();
    IM.loadDevices();
    // 页面开着就定时刷新设备表，手机上线/下线不用手动刷
    if (IM._tm) clearInterval(IM._tm);
    IM._tm = setInterval(function () {
      if (!IM.opened) { clearInterval(IM._tm); IM._tm = null; return; }
      IM.loadDevices();
    }, 15000);
  };

  IM.openPublic = function () { IM.open('public'); };
  IM.openDM = function (id, name) { IM.peerName = name || ''; IM.open(id); };

  // 输入框跟着内容长高，最多 200px，再多就滚动
  function growIm(el) {
    if (!el) return;
    el.style.height = 'auto';
    var h = el.scrollHeight + 2;
    if (h < 36) h = 36;
    if (h > 200) h = 200;
    el.style.height = h + 'px';
  }
  IM.growIm = growIm;

  function bind() {
    var panel = $('#imPanel');
    if (!panel) return;

    // 中文输入法拼写期间不许重绘，拼完/失焦再补
    panel.addEventListener('compositionstart', function () { IM._composing = true; }, true);
    panel.addEventListener('compositionend', function () {
      IM._composing = false;
      if (IM._pending) render(true);
    }, true);
    panel.addEventListener('focusout', function (e) {
      if (e.target && e.target.id === 'imInput') setTimeout(function () { if (IM._pending) render(true); }, 60);
    }, true);

    panel.addEventListener('click', function (e) {
      var t = e.target;
      var p = t.closest('[data-peer]');
      if (p) {
        var id = p.getAttribute('data-peer');
        IM.peer = id;
        IM.peerName = p.getAttribute('data-name') || '';
        render();
        if (id !== 'public') loadDM(id);
        return;
      }
      if (t.closest('#imRefresh')) { IM.reload(); toast('已刷新'); return; }
      if (t.closest('#imSend')) { send(); return; }
      var tb = t.closest('[data-tool]');
      if (tb) {
        var kind = tb.getAttribute('data-tool');
        if (kind === 'emoji') { IM.emojiOpen = !IM.emojiOpen; render(); return; }
        if (kind === 'shot') { shot(); return; }
        pick(kind === 'image');
        return;
      }
      var em = t.closest('[data-emoji]');
      if (em) {
        var box = $('#imInput');
        if (box) {
          box.value = box.value + em.getAttribute('data-emoji');
          box.focus();
        }
        return;
      }
      var rmp = t.closest('[data-rmp]');
      if (rmp) {
        var ri = parseInt(rmp.getAttribute('data-rmp'), 10);
        if (!isNaN(ri)) { pendingFiles.splice(ri, 1); renderPending(); }
        return;
      }
      var th = t.closest('[data-full]');
      if (th) { showFull(th.getAttribute('data-full')); return; }
    });

    panel.addEventListener('input', function (e) {
      if (e.target && e.target.id === 'imInput') growIm(e.target);
    });
    panel.addEventListener('keydown', function (e) {
      if (e.target.id === 'imInput' && e.key === 'Enter' && !e.shiftKey) {
        e.preventDefault();
        send();
      }
    });

    document.addEventListener('contextmenu', function (e) {
      var b = e.target.closest('#imPanel .bubble');
      if (!b) return;
      e.preventDefault();
      var text = b.getAttribute('data-copy') || '';
      var extra = [];
      var img = $('img', b);
      if (img) extra.push({
        label: '保存图片', run: function () {
          var a = document.createElement('a');
          a.href = img.src; a.download = text || 'image.png'; a.click();
        }
      });
      openMenu(e.clientX, e.clientY, text, extra);
    });

    document.addEventListener('click', function (e) {
      if (!e.target.closest('.ctxmenu')) closeMenu();
    });
  }

  document.addEventListener('DOMContentLoaded', function () {
    bind();
    setInterval(function () {
      var l = window.SL && window.SL.link;
      if (l && l.self) IM.self = l.self;
    }, 1500);
  });
})();

document.addEventListener('click', function (ev) {
  var a = ev.target.closest ? ev.target.closest('a.lnk') : null;
  if (!a) return;
  ev.preventDefault();
  var href = a.getAttribute('href') || '';
  if (href) window.open(href, '_blank');
});
