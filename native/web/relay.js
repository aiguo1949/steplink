/* 中转端自己的界面：只看运行状态、端口和通讯日志，不显示电脑端那套功能 */
(function () {
  var $ = function (s) { return document.querySelector(s); };

  function toast(t) {
    var el = $('#rToast');
    if (!el) return;
    el.textContent = t;
    el.classList.add('on');
    clearTimeout(el._t);
    el._t = setTimeout(function () { el.classList.remove('on'); }, 2200);
  }

  function api(u, body) {
    var opt = { headers: { 'Content-Type': 'application/json' } };
    if (body) { opt.method = 'POST'; opt.body = JSON.stringify(body); }
    return fetch(u, opt).then(function (r) { return r.json(); });
  }

  function fmtUptime(s) {
    s = Number(s || 0);
    var d = Math.floor(s / 86400), h = Math.floor((s % 86400) / 3600), m = Math.floor((s % 3600) / 60);
    if (d > 0) return d + ' 天 ' + h + ' 小时';
    if (h > 0) return h + ' 小时 ' + m + ' 分';
    return m + ' 分';
  }

  function setText(sel, txt) {
    var el = $(sel);
    if (!el) return;
    if (el.textContent !== txt) el.textContent = txt;
  }

  // 右上角「更新」：查最新版 → 确认 → 下载替换并自动重启
  function bindUpdate() {
    var btn = $('#rUpd');
    if (!btn || btn.__b) return;
    btn.__b = true;
    btn.addEventListener('click', function () {
      btn.disabled = true;
      var old = btn.textContent;
      btn.textContent = '检查中…';
      api('/api/update/check').then(function (j) {
        btn.disabled = false;
        btn.textContent = old;
        if (!j || !j.ok) { toast((j && j.error) || '检查更新失败'); return; }
        if (!j.newer) { toast('已经是最新版 ' + (j.current || '')); return; }
        var msg = '发现新版本 ' + j.latest + '（当前 ' + j.current + '）\n' + (j.notes || '') + '\n\n现在下载并重启？';
        if (!window.confirm(msg)) return;
        btn.disabled = true;
        btn.textContent = '更新中…';
        api('/api/update/apply', {}).then(function (r) {
          if (r && r.ok) { toast('正在更新，程序会自动重启'); btn.textContent = '重启中…'; }
          else { btn.disabled = false; btn.textContent = old; toast((r && r.error) || '更新失败'); }
        }).catch(function () { btn.disabled = false; btn.textContent = old; toast('更新失败'); });
      }).catch(function () { btn.disabled = false; btn.textContent = '更新'; toast('检查更新失败'); });
    });
  }

  function fmtAgo(ms) {
    if (!ms) return '—';
    var d = Date.now() - Number(ms);
    if (d < 0) d = 0;
    var s2 = Math.floor(d / 1000);
    if (s2 < 60) return s2 + ' 秒前';
    var m = Math.floor(s2 / 60);
    if (m < 60) return m + ' 分钟前';
    return Math.floor(m / 60) + ' 小时前';
  }


  /* 运行详情：一个房间一个板块，从上到下排列 */
  var ROLE_CN = { phone: '手机', mobile: '手机', desktop: '电脑', bridge: '电脑', self: '本机' };

  // 在线时长按分钟显示
  function fmtSince(ms) {
    if (!ms) return '刚上线';
    var m = Math.floor((Date.now() - Number(ms)) / 60000);
    if (m < 1) return '不到 1 分钟';
    if (m < 60) return m + ' 分钟';
    var h = Math.floor(m / 60), mm = m % 60;
    if (h < 24) return mm ? (h + ' 小时 ' + mm + ' 分钟') : (h + ' 小时');
    var d = Math.floor(h / 24);
    return d + ' 天 ' + (h % 24) + ' 小时';
  }

  function renderRooms(rooms, cur) {
    var box = $('#rRoomsWrap');
    if (!box) return;
    // 只显示此刻有设备在线的房间，空房间不再列出来
    var live = (rooms || []).filter(function (r) { return Number(r.peers || 0) > 0; });
    if (!live.length) {
      box.innerHTML = '<div class="rnote">此刻没有设备在线</div>';
      return;
    }
    live.sort(function (a, b) { return Number(b.peers || 0) - Number(a.peers || 0); });
    box.innerHTML = live.map(function (r) {
      var isCur = false;
      var devs = (r.devices || []).filter(function (d) { return d && d.online !== false; });
      // 先上线的排在上面，顺序固定，不随刷新跳动
      devs.sort(function (a, b) { return Number(a.since || 0) - Number(b.since || 0); });
      var lines = devs.map(function (d) {
        var role = ROLE_CN[d.role] || '设备';
        var addr = d.lan ? ('<span class="raddr">' + d.lan + '</span>') : '';
        return '<div class="rdevline"><span class="rdot on"></span><span>' +
          (d.name || d.id || '设备') + '</span><span class="rtag">' + role + '</span>' +
          '<span class="raddr" data-since="' + (d.since || 0) + '">在线 ' + fmtSince(d.since) + '</span>' + addr + '</div>';
      }).join('');
      if (!lines) lines = '<div class="rdevline"><span class="raddr">暂无设备</span></div>';
      return '<div class="rroom">' +
        '<div class="rh1">房间 ' + (r.room || '-') +
        (isCur ? '<span class="rtag">当前</span>' : '') + '</div>' +
        '<div class="rmeta"><span>在线 ' + devs.length + ' 台</span>' +
        '<span>缓存 ' + (r.msgs || 0) + ' 条</span>' +
        (r.lastMs ? '<span>最后活动 ' + fmtAgo(r.lastMs) + '</span>' : '') + '</div>' +
        lines + '</div>';
    }).join('');
  }

  var lastSig = '';

  // 每秒把「在线多久」自己加一秒，不走接口
  // 显示到分钟，10 秒跟一次就够
  setInterval(function () {
    var nodes = document.querySelectorAll('.rdevline [data-since]');
    Array.prototype.forEach.call(nodes, function (el) {
      var since = Number(el.getAttribute('data-since') || 0);
      if (since > 0) el.textContent = '在线 ' + fmtSince(since);
    });
  }, 10000);

  function roomSig(rooms) {
    return (rooms || []).map(function (r) {
      var devs = (r.devices || []).map(function (d) { return (d.id || '') + ':' + (d.since || 0); });
      return (r.room || '') + '[' + devs.join(',') + ']';
    }).sort().join('|');
  }

  function loadStatus() {
    api('/api/status').then(function (j) {
      if (!j || !j.ok) return;
      // 设备进出才会变签名；一样就不重画，界面不闪
      var sig = roomSig(j.rooms || []);
      if (sig !== lastSig) {
        lastSig = sig;
        renderRooms(j.rooms || [], j.room);
      }
    }).catch(function () {});
  }

  var timer = null;

  function loadInfo() {
    api('/api/info').then(function (j) {
      if (!j) return;
      var port = j.port || 8686;
      setText('#rPort', String(port));
      if (window.__slVer && j.version && j.version !== window.__slVer) {
        location.reload();
        return;
      }
      if (j.version) window.__slVer = j.version;
      setText('#rVer', 'v' + (j.version || '') + ' · 中转');
      setText('#rUptime', fmtUptime(j.uptime));

      // rooms 是 [{room, peers, msgs}]，总人数累加
      var rooms = j.rooms || [];
      var n = 0;
      if (Array.isArray(rooms)) {
        rooms.forEach(function (r) { n += Number(r.peers || 0); });
      } else if (rooms && typeof rooms === 'object') {
        for (var k in rooms) {
          if (!Object.prototype.hasOwnProperty.call(rooms, k)) continue;
          var v = rooms[k];
          n += (typeof v === 'number') ? v : Number(v && v.peers || 0);
        }
      }
      setText('#rPeers', String(n));

      var host = (location.hostname && location.hostname !== '127.0.0.1' && location.hostname !== 'localhost')
        ? location.hostname
        : (j.lanUrls && j.lanUrls[0] ? j.lanUrls[0].replace(/^https?:\/\//, '').split(':')[0] : '127.0.0.1');
      setText('#rAddr', '监听 ' + host + ':' + port + ' · 房间号与密钥由两端自己填');
      var inp = $('#rPortIn');
      if (inp && document.activeElement !== inp) inp.value = port;
    }).catch(function () {});
  }

  function loadDevices() {
    api('/api/devices').then(function (j) {
      var list = (j && j.devices) || [];
      var box = $('#rDevList');
      if (!box) return;
      if (!list.length) {
        box.innerHTML = '还没有设备连上来。把电脑端或手机端的中转地址填成本机地址即可。';
        return;
      }
      box.innerHTML = list.map(function (d) {
        var name = d.name || d.id || '设备';
        var role = d.role === 'phone' ? '手机' : d.role === 'desktop' ? '电脑'
          : d.role === 'self' ? '本机' : '设备';
        var addr = d.addr || d.lanAddr || '';
        return '<div class="rdev"><span class="rdot ' + (d.online === false ? '' : 'on') + '"></span>' +
          '<span>' + name + '</span><span class="rtag">' + role + '</span>' +
          '<span class="raddr">' + addr + '</span></div>';
      }).join('');
    }).catch(function () {});
  }

  /* ---------- 通讯日志 ---------- */
  var lastSeq = 0;
  var logCount = 0;
  var KIND_CN = { online: '上线', offline: '离线', msg: '消息', task: '任务', file: '文件', warn: '提示' };

  function pad(n) { return n < 10 ? '0' + n : '' + n; }

  function fmtTime(ms) {
    var d = new Date(ms);
    return pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
  }

  function appendLogs(items) {
    var box = $('#rLogs');
    if (!box || !items || !items.length) return;
    var empty = $('.lempty');
    if (empty) empty.remove();
    var nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 40;
    var frag = document.createDocumentFragment();
    items.forEach(function (it) {
      var row = document.createElement('div');
      row.className = 'lrow';
      var k = it.kind || 'warn';
      row.innerHTML = '<span class="ltime">' + fmtTime(it.ts) + '</span>' +
        '<span class="lkind ' + k + '">' + (KIND_CN[k] || k) + '</span>' +
        '<span class="ltxt"></span>';
      row.querySelector('.ltxt').textContent = it.text || '';
      frag.appendChild(row);
      logCount++;
    });
    box.appendChild(frag);
    // 只留最近 300 条，别越堆越多
    while (box.children.length > 300) box.removeChild(box.firstChild);
    if (nearBottom) box.scrollTop = box.scrollHeight;
    setText('#rLogCnt', logCount + ' 条');
  }

  function loadLog() {
    api('/api/relay/log?since=' + lastSeq).then(function (j) {
      if (!j || !j.ok) return;
      var items = j.items || [];
      if (items.length) {
        lastSeq = items[items.length - 1].seq || lastSeq;
        appendLogs(items);
      } else if (typeof j.last === 'number') {
        lastSeq = j.last;
      }
    }).catch(function () {});
  }

  function load() { loadInfo(); loadDevices(); loadLog(); }

  document.addEventListener('DOMContentLoaded', function () {
    bindUpdate();
    load();
    loadStatus();
    if (timer) clearInterval(timer);
    // 上下线靠这个兜底对齐（5 秒一次）；界面是否重画由 roomSig 决定
    timer = setInterval(function () { load(); loadStatus(); }, 5000);

    var quit = $('#rQuit');
    if (quit) quit.onclick = function () {
      if (!confirm('确定退出中转端？退出后电脑端和手机端会立刻断开。')) return;
      quit.disabled = true;
      quit.textContent = '正在退出…';
      fetch('/api/quit', { method: 'POST' }).then(function () {
        $('#rDead').style.display = 'grid';
        var pill = $('#rPill');
        if (pill) { pill.textContent = '已停止'; pill.style.background = '#2a1d1d'; pill.style.color = '#e08b84'; pill.style.borderColor = '#4a2b2b'; }
        if (timer) { clearInterval(timer); timer = null; }
        setTimeout(function () {
          // 服务已经关了，页面也一起关掉；浏览器不允许就停在这儿
          window.open('', '_self'); window.close();
        }, 400);
      }).catch(function () {
        $('#rDead').style.display = 'grid';
        if (timer) { clearInterval(timer); timer = null; }
      });
    };

    var save = $('#rSave');
    if (save) save.onclick = function () {
      var p = Number(($('#rPortIn') || {}).value || 0);
      if (!p || p < 1 || p > 65535) { toast('端口要在 1-65535 之间'); return; }
      api('/api/settings', { port: p }).then(function (j) {
        if (j && j.ok) toast('已保存，重启中转端后生效');
        else toast((j && j.error) || '保存失败');
      }).catch(function () { toast('保存失败'); });
    };
  });
})();
