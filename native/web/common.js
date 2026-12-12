'use strict';
/* StepLink 前端公共通信层：连接、配对、收发文本/文件/剪贴板 */

(function (global) {
  var CHUNK = 24 * 1024; // 每片原始字节

  function uid(n) {
    var s = '';
    var cs = 'abcdefghijklmnopqrstuvwxyz0123456789';
    n = n || 10;
    for (var i = 0; i < n; i++) s += cs[Math.floor(Math.random() * cs.length)];
    return s;
  }

  function b64(buf) {
    var bytes = new Uint8Array(buf);
    var bin = '';
    var step = 0x8000;
    for (var i = 0; i < bytes.length; i += step) {
      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
    }
    return btoa(bin);
  }

  function unb64(s) {
    var bin = atob(s);
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function Link(opts) {
    this.opts = opts || {};
    this.ws = null;
    this.room = (this.opts.room || '').toUpperCase();
    this.role = this.opts.role || 'mobile';
    this.name = this.opts.name || (this.role === 'desktop' ? '我的电脑' : '手机');
    this.token = this.opts.token || '';
    // 电脑端用固定身份，刷新/重开页面还算同一台设备
    if (this.opts.id) {
      this.id = this.opts.id;
    } else if (this.role === 'desktop') {
      var saved = null;
      try { saved = localStorage.getItem('sl_dev_id'); } catch (e) {}
      if (!saved) {
        saved = 'pc-' + uid(8);
        try { localStorage.setItem('sl_dev_id', saved); } catch (e) {}
      }
      this.id = saved;
    } else {
      this.id = uid(8);
    }
    this.peers = [];
    this.self = null;
    this.retry = 800;
    this.closedByUser = false;
    this.incoming = {};
    this.handlers = {};
    this.log = [];
    this._queue = [];
  }

  Link.prototype.on = function (name, fn) {
    (this.handlers[name] = this.handlers[name] || []).push(fn);
    return this;
  };

  Link.prototype.emit = function (name, data) {
    (this.handlers[name] || []).forEach(function (f) {
      try {
        f(data);
      } catch (e) {
        console.error(e);
      }
    });
  };

  Link.prototype.url = function () {
    var proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
    return proto + location.host + '/ws';
  };

  Link.prototype.connect = function () {
    var self = this;
    this.closedByUser = false;
    this.emit('status', { state: 'connecting' });
    var ws = new WebSocket(this.url());
    this.ws = ws;

    ws.onopen = function () {
      self.retry = 800;
      ws.send(
        JSON.stringify({
          t: 'hello',
          role: self.role,
          room: self.room,
          name: self.name,
          token: self.token,
          id: self.id,
          since: Date.now(),
        })
      );
    };

    ws.onmessage = function (ev) {
      var m;
      try {
        m = JSON.parse(ev.data);
      } catch (e) {
        return;
      }
      self._handle(m);
    };

    ws.onclose = function () {
      self.emit('status', { state: 'offline' });
      if (self.closedByUser) return;
      setTimeout(function () {
        self.connect();
      }, self.retry);
      self.retry = Math.min(self.retry * 1.7, 12000);
    };

    ws.onerror = function () {
      try {
        ws.close();
      } catch (e) {}
    };
  };

  Link.prototype._handle = function (m) {
    var self = this;
    if (m.t === 'welcome') {
      this.self = m.self;
      this.room = m.room;
      this.peers = m.peers || [];
      this.emit('status', { state: 'online' });
      this.emit('welcome', m);
      var q = this._queue.splice(0);
      q.forEach(function (x) {
        self.ws.send(JSON.stringify(x));
      });
      return;
    }
    if (m.t === 'presence') {
      this.peers = m.peers || [];
      this.emit('presence', this.peers);
      return;
    }
    if (m.t === 'msg') {
      this.emit('message', m);
      return;
    }
    if (m.t === 'file') {
      this._file(m);
      return;
    }
    if (m.t === 'tasks-changed') {
      this.emit('tasks-changed', m);
      return;
    }
    if (m.t === 'tasks') {
      this.emit('tasks', m);
      return;
    }
    if (m.t === 'l2') {
      // 传输层 v1：手机已经转成标准结构（正文纯文字 + 附件数组）
      this.emit('l2', m);
      return;
    }
    if (m.t === 'state') {
      // 会话状态（在不在跑 + 排队清单）：两个界面保持一致
      this.emit('state', m);
      return;
    }
    if (m.t === 'typing') {
      this.emit('typing', m);
      return;
    }
    if (m.t === 'error') {
      this.emit('error', m);
      return;
    }
  };

  Link.prototype._file = function (m) {
    var self = this;
    if (m.phase === 'begin') {
      this.incoming[m.id] = { meta: m, parts: [], got: 0 };
      this.emit('file-begin', m);
      return;
    }
    if (m.phase === 'chunk') {
      var st = this.incoming[m.id];
      if (!st) return;
      st.parts.push(unb64(m.data));
      st.got++;
      this.emit('file-progress', { id: m.id, got: st.got, total: st.meta.chunks, meta: st.meta });
      return;
    }
    if (m.phase === 'end') {
      var s = this.incoming[m.id];
      if (!s) return;
      var total = 0;
      s.parts.forEach(function (p) {
        total += p.length;
      });
      var all = new Uint8Array(total);
      var off = 0;
      s.parts.forEach(function (p) {
        all.set(p, off);
        off += p.length;
      });
      var blob = new Blob([all], { type: s.meta.mime || 'application/octet-stream' });
      delete this.incoming[m.id];
      this.emit('file-done', { meta: s.meta, blob: blob });
    }
  };

  Link.prototype._send = function (obj) {
    if (this.ws && this.ws.readyState === 1) this.ws.send(JSON.stringify(obj));
    else this._queue.push(obj);
  };

  Link.prototype.sendMsg = function (body, kind, to, toName) {
    if (!String(body || '').trim()) return;
    var m = { t: 'msg', kind: kind || 'text', body: String(body) };
    if (to) m.to = String(to);
    if (to && toName) m.toName = String(toName);   // 设备表里的 id 可能是 phone:IP，带上名字好让对方认人
    this._send(m);
  };

  // 让电脑执行一条指令（新建文件夹、列目录等）
  Link.prototype.sendAgent = function (body, taskId) {
    if (!String(body || '').trim()) return;
    var m = { t: 'agent', body: String(body) };
    if (taskId) m.task = String(taskId);   // 带 task = 任务详情里的对话，不进聊天
    this._send(m);
  };

  Link.prototype.sendTyping = function () {
    this._send({ t: 'typing' });
  };

  Link.prototype.sendFile = function (file, onProgress, to, toName) {
    var self = this;
    var id = 'f' + uid(12);
    var size = file.size;
    var chunks = Math.max(1, Math.ceil(size / CHUNK));
    var begin = {
      t: 'file',
      phase: 'begin',
      id: id,
      name: file.name || ('文件-' + id),
      size: size,
      mime: file.type || 'application/octet-stream',
      chunks: chunks,
    };
    if (to) begin.to = String(to);
    if (to && toName) begin.toName = String(toName);
    this._send(begin);

    var index = 0;

    function nextChunk() {
      if (index >= chunks) {
        self._send({ t: 'file', phase: 'end', id: id });
        if (onProgress) onProgress(1);
        return;
      }
      var start = index * CHUNK;
      var slice = file.slice(start, Math.min(start + CHUNK, size));
      var fr = new FileReader();
      fr.onload = function () {
        self._send({ t: 'file', phase: 'chunk', id: id, index: index, data: b64(fr.result) });
        index++;
        if (onProgress) onProgress(index / chunks);
        setTimeout(nextChunk, 0);
      };
      fr.onerror = function () {
        if (onProgress) onProgress(-1);
      };
      fr.readAsArrayBuffer(slice);
    }
    nextChunk();
    return id;
  };

  global.StepLink = { Link: Link, uid: uid, b64: b64, unb64: unb64, CHUNK: CHUNK };
})(window);
