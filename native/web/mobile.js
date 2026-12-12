'use strict';
/* StepLink 手机端（浏览器即用，无需装 App） */

(function () {
  var $ = function (s) {
    return document.querySelector(s);
  };
  var params = new URLSearchParams(location.search);
  var room = (params.get('room') || localStorage.getItem('steplink.room') || '').toUpperCase();
  var token = localStorage.getItem('steplink.token') || '';
  var name = localStorage.getItem('steplink.phoneName') || '我的手机';
  var msgs = [];
  var link = null;
  var agentMode = localStorage.getItem('steplink.agentMode') === '1';

  function esc(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }
  function t(ts) {
    var d = new Date(ts);
    return ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
  }
  function bytes(n) {
    if (n < 1024) return n + ' B';
    if (n < 1048576) return (n / 1024).toFixed(1) + ' KB';
    return (n / 1048576).toFixed(1) + ' MB';
  }
  function say(text) {
    var d = document.createElement('div');
    d.className = 'toast';
    d.textContent = text;
    var box = $('#toasts');
    if (!box) {
      box = document.createElement('div');
      box.id = 'toasts';
      document.body.appendChild(box);
    }
    box.appendChild(d);
    setTimeout(function () {
      d.remove();
    }, 1800);
  }

  if (!room) {
    var r = prompt('输入电脑上显示的房间号，例如 ABC123');
    if (r) {
      room = r.toUpperCase().trim();
      localStorage.setItem('steplink.room', room);
    }
  }

  function render() {
    var box = $('#mBody');
    if (!msgs.length) {
      box.innerHTML = '<div class="empty big">还没有消息<br/>发一句试试，电脑上会立刻收到</div>';
      return;
    }
    var myId = link && link.self && link.self.id;
    box.innerHTML = msgs
      .map(function (m) {
        var mine = m.from && m.from.id === myId;
        if (m.t === 'file') {
          return (
            '<div class="bubble ' +
            (mine ? 'me' : 'them') +
            ' filebubble" data-fid="' +
            esc(m.id) +
            '"><div class="fname">' +
            esc(m.name || '') +
            '</div><div class="fmeta">' +
            bytes(m.size || 0) +
            ' · <span class="fpct">' +
            (mine ? '已发送' : '接收中') +
            '</span></div><div class="ftrack"><div class="fprog"></div></div><div class="ftime">' +
            t(m.ts) +
            '</div></div>'
          );
        }
        if (m.kind === 'agent') {
          return (
            '<div class="bubble ' + (mine ? 'me' : 'them') + ' agent"><div class="apptag">' +
            (m.ok === false ? 'Amoo · 没做成' : 'Amoo · 已执行') +
            '</div><div class="body pre">' + esc(m.body) + '</div><div class="ftime">' + t(m.ts) + '</div></div>'
          );
        }
        if (m.kind === 'notice') {
          return (
            '<div class="bubble ' + (mine ? 'me' : 'them') + ' notice"><div class="apptag">' +
            esc(m.app || '通知') + '</div>' +
            (m.title ? '<div class="ntitle">' + esc(m.title) + '</div>' : '') +
            '<div class="body">' + esc(m.body) + '</div><div class="ftime">' + t(m.ts) + '</div></div>'
          );
        }
        return (
          '<div class="bubble ' +
          (mine ? 'me' : 'them') +
          '">' +
          (m.kind === 'clip' ? '<div class="cliptag">剪贴板</div>' : '') +
          '<div class="body">' +
          esc(m.body) +
          '</div><div class="ftime">' +
          t(m.ts) +
          '</div></div>'
        );
      })
      .join('');
    box.scrollTop = box.scrollHeight;
  }

  function boot() {
    $('#mRoom').textContent = '房间 ' + (room || '-');
    if (!room) return;
    link = new StepLink.Link({ room: room, role: 'mobile', name: name, token: token });

    link.on('status', function (s) {
      $('#mDot').className = 'dot ' + (s.state === 'online' ? 'on' : 'off');
      $('#mConn').textContent = s.state === 'online' ? '已连接' : s.state === 'connecting' ? '连接中' : '已断开';
    });

    link.on('welcome', function (w) {
      $('#mRoom').textContent = '房间 ' + w.room;
      var peers = (w.peers || []).filter(function (p) {
        return p.role !== 'mobile';
      });
      $('#mTitle').textContent = peers.length ? peers[0].name || '电脑' : '等待电脑上线';
      (w.history || []).forEach(function (m) {
        if (m.t === 'msg' || m.t === 'file') msgs.push(m);
      });
      render();
    });

    link.on('presence', function (peers) {
      var p = (peers || []).filter(function (x) {
        return x.role === 'desktop';
      });
      $('#mTitle').textContent = p.length ? p[0].name || '电脑' : '等待电脑上线';
    });

    link.on('message', function (m) {
      if (msgs.some(function (x) { return x.id === m.id; })) return;
      msgs.push(m);
      render();
      if (navigator.vibrate && document.visibilityState !== 'visible') navigator.vibrate(30);
    });

    link.on('file-begin', function (m) {
      if (msgs.some(function (x) { return x.id === m.id; })) return;
      msgs.push({ t: 'file', id: m.id, ts: m.ts, from: m.from, name: m.name, size: m.size, chunks: m.chunks });
      render();
    });

    link.on('file-progress', function (p) {
      var el = document.querySelector('[data-fid="' + p.id + '"]');
      if (el) {
        var pct = Math.round((p.got / p.total) * 100);
        el.querySelector('.fprog').style.width = pct + '%';
        el.querySelector('.fpct').textContent = pct + '%';
      }
    });

    link.on('file-done', function (d) {
      var el = document.querySelector('[data-fid="' + d.meta.id + '"]');
      var url = URL.createObjectURL(d.blob);
      if (el) {
        el.classList.add('done');
        el.querySelector('.fprog').style.width = '100%';
        el.querySelector('.fpct').textContent = '点击保存';
        el.addEventListener('click', function () {
          var a = document.createElement('a');
          a.href = url;
          a.download = d.meta.name;
          a.click();
        });
      }
      say('收到文件 ' + d.meta.name);
    });

    link.connect();
  }

  function send() {
    var el = $('#mInput');
    var v = el.value.trim();
    if (!v) return;
    if (!link || !link.self) return say('还没连上电脑');
    if (agentMode) link.sendAgent(v);
    else link.sendMsg(v, 'text');
    el.value = '';
    el.style.height = '';
    if (el.scrollHeight) {
      var h = el.scrollHeight + 2;
      if (h < 36) h = 36;
      el.style.height = h + 'px';
    }
  }

  document.addEventListener('DOMContentLoaded', function () {
    boot();
    $('#mSend').addEventListener('click', send);
    var mi = $('#mInput');
    if (mi) {
      var grow = function () {
        mi.style.height = 'auto';
        var h = mi.scrollHeight + 2;
        if (h < 36) h = 36;
        if (h > 160) h = 160;
        mi.style.height = h + 'px';
      };
      mi.addEventListener('input', grow);
      mi.addEventListener('focus', grow);
      window.addEventListener('resize', grow);
      grow();
      mi.addEventListener('keydown', function (e) {
        if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send(); }
      });
    }
    var modeBtn = $('#mAgentMode');
    function paintMode() {
      modeBtn.textContent = '操作电脑：' + (agentMode ? '开' : '关');
      modeBtn.classList.toggle('on', agentMode);
      var ca = $('#mQuickChat');
      var cb = $('#mQuickAgent');
      if (ca) ca.hidden = agentMode;
      if (cb) cb.hidden = !agentMode;
      var inp = $('#mInput');
      if (inp) inp.placeholder = agentMode ? '让 Amoo 在电脑上做什么…' : '说点什么…';
    }
    modeBtn.addEventListener('click', function () {
      agentMode = !agentMode;
      localStorage.setItem('steplink.agentMode', agentMode ? '1' : '0');
      paintMode();
      say(agentMode ? '已切到操作电脑模式' : '已切回聊天模式');
    });
    paintMode();

    document.querySelectorAll('#mQuickAgent .cmd').forEach(function (c) {
      c.addEventListener('click', function () {
        if (!link || !link.self) return say('还没连上电脑');
        var text = c.getAttribute('data-say') || c.textContent.trim();
        if (text === '新建文件夹') {
          var n = prompt('文件夹叫什么？建在桌面');
          if (!n) return;
          text = '在桌面新建一个叫' + n + '的文件夹';
        }
        link.sendAgent(text);
      });
    });

    document.querySelectorAll('.quick').forEach(function (q) {
      q.addEventListener('click', function () {
        if (!link || !link.self) return say('还没连上电脑');
        link.sendMsg(q.textContent.trim(), 'text');
      });
    });
    $('#mPhoto').addEventListener('click', function () {
      $('#mPhotoInput').click();
    });
    $('#mFile').addEventListener('click', function () {
      $('#mFileInput').click();
    });
    ['mPhotoInput', 'mFileInput'].forEach(function (id) {
      $('#' + id).addEventListener('change', function (e) {
        var f = e.target.files[0];
        if (!f) return;
        link.sendFile(f);
        e.target.value = '';
      });
    });
    $('#mClip').addEventListener('click', function () {
      if (navigator.clipboard && navigator.clipboard.readText) {
        navigator.clipboard.readText().then(function (t) {
          if (!t) return say('剪贴板是空的');
          link.sendMsg(t, 'clip');
        }).catch(function () {
          say('浏览器没给剪贴板权限');
        });
      } else {
        say('这个浏览器不支持读剪贴板');
      }
    });
    $('#mJoin').addEventListener('click', function () {
      var r = prompt('房间号', room || '');
      if (r) {
        localStorage.setItem('steplink.room', r.toUpperCase().trim());
        location.search = '?room=' + encodeURIComponent(r.toUpperCase().trim());
      }
    });
  });
})();
