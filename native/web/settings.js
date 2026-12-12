/* 设置：本机、中转服务器、房间号、加密码、开机自启、局域网设备 */
(function () {
  var $ = function (s, r) { return (r || document).querySelector(s); };

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function api(u, body) {
    var opt = { headers: { 'Content-Type': 'application/json' } };
    if (body) { opt.method = 'POST'; opt.body = JSON.stringify(body); }
    var ctl = window.AbortController ? new AbortController() : null;
    var timer = null;
    if (ctl) {
      opt.signal = ctl.signal;
      // 安装/启动这类操作后端耗时较长，给 60 秒；普通请求也够用
      timer = setTimeout(function () { try { ctl.abort(); } catch (e) {} }, 60000);
    }
    return fetch(u, opt).then(function (r) { return r.json(); }).finally(function () {
      if (timer) clearTimeout(timer);
    });
  }

  var Set = {
    opened: false,
    data: null,
    peers: [],
    timer: null
  };
  window.Settings = Set;

  function row(label, hint, input) {
    return '<div class="setrow"><div class="setlabel">' + esc(label) +
      (hint ? '<div class="sethint">' + esc(hint) + '</div>' : '') + '</div>' +
      '<div class="setfield">' + input + '</div></div>';
  }

  function peersHtml() {
    var peers = (Set.peers || []).filter(function (p) { return !p.self; });
    return peers.length
      ? peers.map(function (p) {
        return '<div class="lanrow"><span class="lankind">' + esc(p.kind) + '</span>' +
          '<span class="lanname">' + esc(p.name || p.id) + '</span>' +
          '<span class="lanaddr">' + esc(p.ip + ':' + p.port) + '</span></div>';
      }).join('')
      : '<div class="sethint">暂时没有发现同房间、同密码的设备</div>';
  }

  // 只刷设备那一块，别把整张表单重画（会把用户正在填的内容冲掉）
  function renderPeers() {
    var box = $('#setPeerBox');
    if (box) box.innerHTML = peersHtml();
  }

  function render() {
    var head = $('#setHead');
    var body = $('#setBody');
    if (!head || !body) return;
    var d = Set.data || {};

    head.innerHTML = '<div class="mhead-left"><div class="mtitle">设置</div>' +
      '<div class="msub">本机信息、中转服务器、加密码和开机自启都在这里</div></div>' +
      '<div class="mhead-right"><button class="ghost" id="setSave">保存</button></div>';


    body.innerHTML =
      '<div class="setwrap">' +
      '<div class="setcard"><div class="settitle">本机</div>' +
      row('设备名称', '显示在别人设备列表里的名字',
        '<input id="setName" value="' + esc(d.name || '') + '" />') +
      row('本机监听端口', '默认 8686，改了要重启电脑端',
        '<input id="setPort" type="number" value="' + (d.port || 8686) + '" />') +
      '</div>' +

      '<div class="setcard"><div class="settitle">中转服务器</div>' +
      '<div class="sethint" style="margin-bottom:8px">不在同一个局域网时，通过中转服务器互联；不填就只走局域网</div>' +
      row('服务器 IP', '只填 IP 或域名，不要带 ws:// 和端口', '<input id="setRelayHost" value="' + esc(d.relayHost || '') + '" placeholder="例如 127.0.0.1，留空表示不用中转" />') +
      row('端口', '中转端监听的端口，默认 8686（地址栏里不用再写端口）',
        '<input id="setRelayPort" type="number" value="' + (d.relayPort || 8686) + '" />') +
      '</div>' +

      '<div class="setcard"><div class="settitle">房间与加密码</div>' +
      row('房间号', '房间号一样才互相可见', '<input id="setRoom" value="' + esc(d.room || '') + '" />') +
      row('加密码', '默认不需要；填了以后对方必须一致才能连上',
        '<input id="setPassword" type="password" value="' + esc(d.password || '') + '" placeholder="留空表示不需要" />') +
      '</div>' +

      '<div class="setcard"><div class="settitle">电脑大脑 <span class="sethint">选「大模型执行」时用这里的配置</span></div>' +
      row('模型接口地址', '默认阶跃接口，兼容 OpenAI 格式的其他服务也能填',
        '<input id="setBrainBase" value="' + esc(d.brainBase || '') + '" placeholder="https://api.stepfun.com/v1" />') +
      row('API Key', '只存在本机配置文件里，不会外传',
        '<input id="setBrainKey" type="password" value="' + esc(d.brainKey || '') + '" placeholder="填模型服务的 key" />') +
      row('模型名', '不填默认 step-2-16k',
        '<input id="setBrainModel" value="' + esc(d.brainModel || '') + '" placeholder="step-2-16k" />') +
      '</div>' +

      '<div class="setcard"><div class="settitle">OpenClaw 助手 <span class="sethint">装在本机，可白用 Step 官方免费模型</span></div>' +
      '<div class="sethint" id="ocStatus" style="margin-bottom:8px">读取中…</div>' +
      '<div class="setrow"><div class="setlabel">安装与运行<div class="sethint">一键装到本机；启动后 StepLink 可以把任务交给它跑</div></div>' +
      '<div class="setfield" style="display:flex;gap:6px;flex-wrap:wrap">' +
      '<button class="ghost" id="ocInstall">一键安装</button>' +
      '<button class="ghost" id="ocStart">启动</button>' +
      '<button class="ghost" id="ocStop">停止</button>' +
      '<button class="ghost" id="ocConfig">配置目录</button>' +
      '</div></div>' +
      '<div class="setrow"><div class="setlabel">绑定 Step 官方模型<div class="sethint">把官方给你的那条命令整条粘进来，会自动认出 app-id 和 app-token；也可以直接填下面两个值</div></div>' +
      '<div class="setfield"><textarea id="ocCmd" rows="2" placeholder="curl -fsSL http://static.stepfun.com/static/openclaw/install.sh | bash -s -- --app-id &quot;435162&quot; --app-token &quot;xxxxxx&quot;"></textarea></div></div>' +
      '<div class="setrow"><div class="setlabel">App ID</div>' +
      '<div class="setfield"><input id="ocAppId" placeholder="例如 435162" /></div></div>' +
      '<div class="setrow"><div class="setlabel">App Token（官方 Key）<div class="sethint">只写进本机 openclaw 配置，不上传</div></div>' +
      '<div class="setfield"><input id="ocToken" type="password" placeholder="粘贴官方给的 token" /></div></div>' +
      '<div class="setrow"><div class="setlabel"></div><div class="setfield"><button class="ghost" id="ocBind">绑定</button></div></div>' +
      '<div class="sethint" id="ocLog" style="margin-top:6px;white-space:pre-wrap;max-height:120px;overflow:auto"></div>' +
      '</div>' +

      '<div class="setcard"><div class="settitle">启动</div>' +
      '<div class="setrow"><div class="setlabel">开机自启动<div class="sethint">开机后自动运行电脑端，直接打开界面</div></div>' +
      '<div class="setfield"><label class="switch"><input type="checkbox" id="setAuto"' +
      (d.autoStart ? ' checked' : '') + ' /><span></span></label></div></div>' +
      '<div class="setrow"><div class="setlabel">停止运行<div class="sethint">关掉界面后服务还在跑的话，点这里彻底退出</div></div>' +
      '<div class="setfield"><button class="ghost" id="setQuit">停止并退出</button></div></div>' +
      '</div>' +

      '<div class="setcard"><div class="settitle">缓存 <span class="sethint">聊天里的图片和文件都会存在本机，这里可以直接清理</span></div>' +
      '<div class="sethint" id="setCacheInfo" style="margin-bottom:8px">读取中…</div>' +
      row('按日期清理', '选中日期后，这天及更早的图片和文件都会被删掉',
        '<input id="setCacheDate" type="date" /><button class="ghost" id="setCacheClean" style="margin-left:8px">清理</button>') +
      '<div class="setrow"><div class="setlabel">打开缓存目录<div class="sethint">想自己手动删，直接打开文件夹</div></div>' +
      '<div class="setfield"><button class="ghost" id="setCacheOpen">打开目录</button></div></div>' +
      '</div>' +

      '<div class="setcard"><div class="settitle">同步</div>' +
      '<div class="setrow"><div class="setlabel">只读模式<div class="sethint">开了就不轮询手机，把接收位置让给官方 Amoo；需要最新时手动刷新</div></div>' +
      '<div class="setfield"><label class="switch"><input type="checkbox" id="setReadOnly"' +
      (d.readOnly ? ' checked' : '') + ' /><span></span></label></div></div>' +
      '</div>' +

      '<div class="setcard"><div class="settitle">局域网设备 <span class="sethint">同房间号 + 同加密码</span></div>' +
      '<div class="lanlist" id="setPeerBox">' + peersHtml() + '</div>' +
      '<div class="sethint" style="margin-top:8px">每 5 秒自动扫描，最近 15 秒内有响应的才算在线</div>' +
      '</div>' +
      '</div>';
    bindQuit();
    bindCache();
    bindOclaw();
  }

  function ocPost(path, body) {
    return api(path, body === undefined ? {} : body);
  }

  function renderOclaw(st) {
    var box = $('#ocStatus');
    if (!box) return;
    if (!st || !st.ok) { box.textContent = '读不到 OpenClaw 状态'; return; }
    var bits = [];
    bits.push(st.node ? 'Node 已装' : '没检测到 Node.js（安装前要先装）');
    bits.push(st.installed ? (st.version || 'OpenClaw 已装') : 'OpenClaw 未装');
    bits.push(st.running ? '正在运行' : '未运行');
    bits.push(st.bound ? ('已绑定 Step 模型（AppID ' + (st.appId || '') + '）') : '未绑定 Step 模型');
    if (st.busy) bits.push('正在' + ({installing:'安装', starting:'启动', binding:'绑定'}[st.busy] || st.busy) + '…');
    box.textContent = bits.join(' · ');
    var log = $('#ocLog');
    if (log && st.log) log.textContent = st.log;
    if (st.appId && $('#ocAppId') && !$('#ocAppId').value) $('#ocAppId').value = st.appId;
  }

  var ocTimer = null;
  function pollOclaw() {
    api('/api/openclaw/status').then(function (st) {
      renderOclaw(st);
      if (st && st.busy) {
        if (ocTimer) clearTimeout(ocTimer);
        ocTimer = setTimeout(pollOclaw, 2000);
      }
    }).catch(function () {});
  }

  function bindOclaw() {
    var bind = function (id, fn) {
      var el = $('#' + id);
      if (el) el.onclick = fn;
    };
    bind('ocInstall', function () {
      if (!confirm('在本机安装 OpenClaw？需要联网，安装过程可能几分钟。')) return;
      toast('开始安装，稍等…');
      ocPost('/api/openclaw/install').then(function (j) {
        if (!j || !j.ok) { toast((j && j.error) || '安装没开始'); return; }
        if (ocTimer) clearTimeout(ocTimer);
        ocTimer = setTimeout(pollOclaw, 1500);
      }).catch(function () { toast('安装没开始'); });
    });
    bind('ocStart', function () {
      toast('正在启动…');
      ocPost('/api/openclaw/start').then(function (j) {
        toast(j && j.ok ? ((j.note) || '已发出启动命令') : ((j && j.error) || '启动失败'));
        setTimeout(pollOclaw, 3000);
      }).catch(function () { toast('启动失败'); });
    });
    bind('ocStop', function () {
      if (!confirm('停掉本机的 OpenClaw？')) return;
      ocPost('/api/openclaw/stop').then(function (j) {
        toast(j && j.ok ? '已停止' : ((j && j.error) || '停止失败'));
        setTimeout(pollOclaw, 1500);
      }).catch(function () { toast('停止失败'); });
    });
    bind('ocConfig', function () {
      ocPost('/api/openclaw/config').then(function (j) {
        toast(j && j.ok ? ('已打开：' + j.dir) : ((j && (j.dir || j.error)) || '打不开'));
      }).catch(function () { toast('打不开'); });
    });
    bind('ocBind', function () {
      var payload = {
        command: ($('#ocCmd') || {}).value || '',
        appId: ($('#ocAppId') || {}).value || '',
        appToken: ($('#ocToken') || {}).value || '',
      };
      if (!payload.command && (!payload.appId || !payload.appToken)) {
        toast('把官方命令整条粘进来，或者把 App ID 和 Token 都填上');
        return;
      }
      ocPost('/api/openclaw/bind', payload).then(function (j) {
        if (j && j.ok) {
          toast('已绑定' + (j.note ? '（' + j.note + '）' : ''));
          if ($('#ocToken')) $('#ocToken').value = '';
          pollOclaw();
        } else {
          toast((j && j.error) || '绑定失败');
        }
      }).catch(function () { toast('绑定失败'); });
    });
    pollOclaw();
  }

  function fmtSize(n) {
    n = Number(n || 0);
    if (n < 1024) return n + ' B';
    if (n < 1024 * 1024) return (n / 1024).toFixed(0) + ' KB';
    if (n < 1024 * 1024 * 1024) return (n / 1024 / 1024).toFixed(1) + ' MB';
    return (n / 1024 / 1024 / 1024).toFixed(2) + ' GB';
  }

  function loadCacheInfo() {
    var box = $('#setCacheInfo');
    if (!box) return;
    api('/api/cache/info').then(function (j) {
      if (!j || !j.ok) { box.textContent = '读不到缓存信息'; return; }
      var txt = '共 ' + j.count + ' 个文件，占用 ' + fmtSize(j.size);
      var days = (j.days || []).slice(0, 4).map(function (d) {
        return d.day + ' ' + d.count + '个/' + fmtSize(d.size);
      });
      if (days.length) txt += '（最近：' + days.join('，') + '）';
      box.textContent = txt;
    }).catch(function () { box.textContent = '读不到缓存信息'; });
  }

  function bindCache() {
    var openBtn = $('#setCacheOpen');
    if (openBtn) {
      openBtn.onclick = function () {
        api('/api/cache/open', {}).then(function (j) {
          if (j && j.ok) toast('已打开：' + j.dir);
          else toast((j && j.error) || '打不开目录');
        }).catch(function () { toast('打不开目录'); });
      };
    }
    var cleanBtn = $('#setCacheClean');
    if (cleanBtn) {
      cleanBtn.onclick = function () {
        var el = $('#setCacheDate');
        var day = el ? el.value : '';
        if (!day) { toast('先选一个日期'); return; }
        if (!confirm('删掉 ' + day + ' 及更早的图片和文件缓存？删掉就找不回来了')) return;
        api('/api/cache/clean', { before: day }).then(function (j) {
          if (j && j.ok) {
            toast('已删除 ' + j.removed + ' 个文件，释放 ' + fmtSize(j.freed));
            loadCacheInfo();
          } else {
            toast((j && j.error) || '清理失败');
          }
        }).catch(function () { toast('清理失败'); });
      };
    }
    loadCacheInfo();
  }
  Set.render = render;

  function load() {
    api('/api/settings').then(function (j) {
      if (j && j.ok) Set.data = j.settings;
      return api('/api/lan');
    }).then(function (j) {
      if (j && j.ok) Set.peers = j.peers || [];
      render();
    }).catch(function () { render(); });
  }

  function bindQuit() {
    var b = $('#setQuit');
    if (!b) return;
    b.onclick = function () {
      if (!confirm('确定停止 StepLink 并退出？')) return;
      fetch('/api/quit', { method: 'POST' }).then(function () {
        document.body.innerHTML =
          '<div style="display:grid;place-items:center;height:100vh;color:#8b93a3;font-size:14px">' +
          'StepLink 已停止，可以直接关掉这个页面</div>';
      }).catch(function () {
        alert('停止失败');
      });
    };
  }

  function save() {
    var body = {
      name: ($('#setName') || {}).value || '',
      port: Number((($('#setPort') || {}).value) || 0),
      relayHost: ($('#setRelayHost') || {}).value || '',
      relayPort: Number((($('#setRelayPort') || {}).value) || 0),
      room: ($('#setRoom') || {}).value || '',
      password: ($('#setPassword') || {}).value || '',
      autoStart: !!($('#setAuto') && $('#setAuto').checked),
      readOnly: !!($('#setReadOnly') && $('#setReadOnly').checked),
      brainKey: ($('#setBrainKey') || {}).value || '',
      brainBase: ($('#setBrainBase') || {}).value || '',
      brainModel: ($('#setBrainModel') || {}).value || '',
    };
    api('/api/settings', body).then(function (j) {
      if (j && j.ok) {
        toast('已保存' + (j.autoStartError ? '（自启设置失败：' + j.autoStartError + '）' : ''));
        if (window.reloadReadOnly) window.reloadReadOnly();
        load();
        // 顶部内外网状态跟着刷新，不然会一直挂着旧状态
        if (window.refreshWan) window.refreshWan();
      } else {
        toast((j && j.error) || '保存失败');
      }
    });
  }

  Set.open = function () {
    Set.opened = true;
    if (window.SL && window.SL.showSettings) window.SL.showSettings();
    render();
    load();
    if (Set.timer) clearInterval(Set.timer);
    Set.timer = setInterval(function () {
      if (!Set.opened) return;
      api('/api/lan').then(function (j) {
        if (j && j.ok) { Set.peers = j.peers || []; renderPeers(); }
      }).catch(function () {});
    }, 5000);
  };

  document.addEventListener('DOMContentLoaded', function () {
    var panel = $('#setPanel');
    if (!panel) return;
    panel.addEventListener('click', function (e) {
      if (e.target.closest('#setSave')) { save(); }
    });
  });
})();
