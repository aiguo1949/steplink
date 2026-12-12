/* 消息与通知：聊天与短信 / 手机推送通知 / 电话与通讯录 三个页签
   数据来源：采集端上报的通知、手机的短信、通话记录、通讯录 */
(function () {
  var $ = function (s, r) { return (r || document).querySelector(s); };
  var $$ = function (s, r) { return Array.prototype.slice.call((r || document).querySelectorAll(s)); };

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function hm(ts) {
    if (!ts) return '';
    var d = new Date(Number(ts)), n = new Date();
    var t = ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
    if (d.toDateString() === n.toDateString()) return t;
    return (d.getMonth() + 1) + '-' + ('0' + d.getDate()).slice(-2) + ' ' + t;
  }
  function api(u) {
    // 带时间戳，避免浏览器拿缓存，点了刷新才是真的重新取
    var sep = u.indexOf('?') >= 0 ? '&' : '?';
    return fetch(u + sep + '_=' + Date.now(), { cache: 'no-store' })
      .then(function (r) { return r.json(); });
  }
  function postApi(u, body) {
    return fetch(u, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body || {})
    }).then(function (r) { return r.json(); });
  }

  function copy(text) {
    if (!text) return;
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(function () { toast('已复制'); }, function () { fb(text); });
    } else fb(text);
  }
  function fb(t) {
    var a = document.createElement('textarea');
    a.value = t; document.body.appendChild(a); a.select();
    try { document.execCommand('copy'); toast('已复制'); } catch (e) {}
    document.body.removeChild(a);
  }

  var APP = [
    { key: 'all', name: '全部会话' },
    { key: 'wechat', name: '微信' },
    { key: 'workwx', name: '企微' },
    { key: 'dingtalk', name: '钉钉' },
    { key: 'feishu', name: '飞书' },
    { key: 'qq', name: 'QQ/TIM' },
    { key: 'im', name: '其它聊天' },
    { key: 'sms', name: '短信' },
  ];

  // 聊天软件识别：包名最准，其次看应用名
  var IM_PKG = /tencent\.mm|tencent\.wework|alibaba\.android\.rimet|ss\.android\.lark|tencent\.mobileqq|tencent\.tim|telegram|whatsapp|naver\.line|facebook\.orca|immomo|soulapp|weibo|xiaohongshu|douyin|kuaishou/i;
  var IM_NAME = /微信|企业微信|企微|QQ|TIM|钉钉|飞书|Lark|Telegram|WhatsApp|Signal|LINE|Messenger|陌陌|Soul|探探|私信/i;
  var NOTICE_CAT = [
    { key: 'all', name: '全部推送' },
    { key: 'im', name: '即时通讯' },
    { key: 'social', name: '社交互动' },
    { key: 'pay', name: '交易账单' },
    { key: 'logi', name: '物流出行' },
    { key: 'safe', name: '系统安全' },
    { key: 'news', name: '其他资讯' },
  ];

  function appKey(name, pkg) {
    var n = String(name || '');
    var p = String(pkg || '');
    if (/tencent\.mm/.test(p)) return 'wechat';
    if (/tencent\.wework/.test(p)) return 'workwx';
    if (/alibaba\.android\.rimet/.test(p)) return 'dingtalk';
    if (/ss\.android\.lark/.test(p)) return 'feishu';
    if (/(tencent\.mobileqq|tencent\.tim)/.test(p)) return 'qq';
    if (/微信/.test(n) && !/企业微信/.test(n)) return 'wechat';
    if (/企业微信|企微/.test(n)) return 'workwx';
    if (/钉钉/.test(n)) return 'dingtalk';
    if (/飞书|lark/i.test(n)) return 'feishu';
    if (/QQ|TIM/i.test(n)) return 'qq';
    if (/短信|信息/.test(n)) return 'sms';
    if (IM_PKG.test(p) || IM_NAME.test(n)) return 'im';
    return 'other';
  }

  // 是不是聊天软件（“聊天与短信”只收这类）
  function isChatApp(app, pkg) {
    var k = appKey(app, pkg);
    return k !== 'other';
  }

  // 会话名：优先后端给的 conv，其次标题，最后从「张三: 内容」里拆
  function convOf(n) {
    var c = String(n.conv || '').trim();
    if (c) return c;
    var t = String(n.title || '').trim();
    var a = String(n.app || '').trim();
    if (t && t !== a && t !== '微信' && t !== '消息' && t !== '新消息' && t !== '通知') return t;
    var b = String(n.body || '').trim();
    var i = b.indexOf(':');
    if (i < 0) i = b.indexOf('：');
    if (i > 0 && i <= 24) return b.slice(0, i).trim();
    return '';
  }

  function avatarOf(app, pkg) {
    var k = appKey(app, pkg);
    if (k === 'wechat') return '微';
    if (k === 'workwx') return '企';
    if (k === 'dingtalk') return '钉';
    if (k === 'feishu') return '飞';
    if (k === 'qq') return 'Q';
    if (k === 'sms') return '信';
    return String(app || '·').slice(0, 1);
  }

  // 短信里把号码换成通讯录名字
  function nameOfNumber(num) {
    var raw = String(num || '');
    var key = raw.replace(/[\s\-]/g, '');
    var list = Msg.contacts || [];
    for (var i = 0; i < list.length; i++) {
      var n = String(list[i].number || '').replace(/[\s\-]/g, '');
      if (!n || !key) continue;
      if (n === key || (n.length >= 7 && key.length >= 7 && n.slice(-11) === key.slice(-11))) {
        return String(list[i].name || raw);
      }
    }
    return raw;
  }
  function catKey(app, text) {
    var t = String(app || '') + String(text || '');
    if (/微信|QQ|TIM|钉钉|飞书|企微|企业微信|Telegram|WhatsApp/i.test(t)) return 'im';
    if (/微博|小红书|抖音|快手|B站|哔哩|知乎|贴吧/.test(t)) return 'social';
    if (/银行|支付|账单|花呗|信用卡|京东|淘宝|拼多多|美团/.test(t)) return 'pay';
    if (/快递|物流|菜鸟|顺丰|京东物流|出行|滴滴|12306|航旅/.test(t)) return 'logi';
    if (/安全|系统|更新|电量|存储/.test(t)) return 'safe';
    return 'news';
  }

  var Msg = {
    tab: 'chat',        // chat | notice | phone
    app: 'all',
    cat: 'all',
    kw: '',
    convs: [],          // 聊天与短信会话
    cur: null,          // 当前会话 key
    notices: [],
    curNotice: null,
    sms: [],
    calls: [],
    contacts: [],
    callFilter: 'all',
    contactKw: '',
    dial: '',
    hidden: {}
  };
  window.Msg = Msg;

  /* ---------------- 数据 ---------------- */

  Msg.load = function () {
    return Promise.all([
      api('/api/history?channel=notice').then(function (j) {
        Msg.notices = (j && j.messages) || [];
      }).catch(function () {}),
      api('/api/phone/sms?limit=300').then(function (j) {
        Msg.sms = (j && j.items) || [];
      }).catch(function () {}),
      api('/api/phone/calls?limit=300').then(function (j) {
        Msg.calls = (j && j.items) || [];
      }).catch(function () {}),
      api('/api/phone/contacts').then(function (j) {
        Msg.contacts = (j && j.ok && j.items) || [];
      }).catch(function () {})
    ]).then(function () {
      rescan();
      render();
    });
  };

  // 点「刷新」：真的重新拉一遍，完事再提示
  Msg.refresh = function () {
    var btn = $('#msgRefresh');
    if (btn) {
      btn.disabled = true;
      btn.textContent = '刷新中…';
    }
    Msg.load().then(function () {
      var b2 = $('#msgRefresh');
      if (b2) { b2.disabled = false; b2.textContent = '刷新'; }
      toast('已刷新');
    }).catch(function () {
      var b3 = $('#msgRefresh');
      if (b3) { b3.disabled = false; b3.textContent = '刷新'; }
      toast('刷新失败，检查手机是否在线');
    });
  };

  // 把通知和短信揉成「会话」：同一个聊天软件里，不同的群和个人各算一条
  function rescan() {
    var map = {};
    function push(key, appName, pkg, title, sender, preview, ts, unread) {
      var c = map[key];
      if (!c) {
        c = map[key] = {
          key: key, app: appName, appKey: appKey(appName, pkg), title: title,
          avatar: avatarOf(appName, pkg), msgs: [], unread: 0
        };
      }
      c.msgs.push({ title: title, sender: sender, body: preview, ts: ts });
      if (ts >= (c.ts || 0)) { c.ts = ts; c.preview = preview; }
      if (unread) c.unread++;
    }
    (Msg.notices || []).forEach(function (n) {
      if (Msg.hidden[n.id]) return;
      var a = n.app || '通知';
      if (!isChatApp(a, n.pkg)) return;           // 只收聊天软件
      var conv = convOf(n);
      var body = String(n.body || '');
      if (!conv && !body) return;                 // 只有标题的空通知不进聊天列表
      // 群里常见「张三: 内容」，把说话人单独拆出来
      var sender = '';
      var m2 = /^([^:：\n]{1,12})[:：]\s*([\s\S]+)$/.exec(body);
      if (m2 && m2[1] !== conv) { sender = m2[1]; body = m2[2]; }
      var k = 'im:' + a + '|' + conv;
      push(k, a, n.pkg, conv || (a + ' 通知'), sender, body, n.ts || 0, true);
    });
    (Msg.sms || []).forEach(function (m) {
      var addr = m.address || '未知';
      var nm = nameOfNumber(addr);
      var k = 'sms:' + addr;
      push(k, '短信', 'sms', nm, '', m.body || '', Number(m.date || 0), m.type === 1);
    });
    Msg.convs = Object.keys(map).map(function (k) { return map[k]; })
      .sort(function (a, b) { return (b.ts || 0) - (a.ts || 0); });
  }

  /* ---------------- 统计 ---------------- */

  function stats() {
    var unreadChat = 0;
    Msg.convs.forEach(function (c) { unreadChat += c.unread; });
    var unreadSms = (Msg.sms || []).filter(function (m) { return m.type === 1; }).length;
    var unreadNotice = (Msg.notices || []).filter(function (n) { return !Msg.hidden[n.id]; }).length;
    var missed = (Msg.calls || []).filter(function (c) { return c.type === 3; }).length;
    return { unreadChat: unreadChat, unreadSms: unreadSms, unreadNotice: unreadNotice, missed: missed };
  }

  /* ---------------- 渲染 ---------------- */

  function pill(n, text, color) {
    return '<span class="mpill" style="color:' + color + ';border-color:' + color + '33">' +
      (n > 0 ? n + ' ' : '') + text + '</span>';
  }

  function renderHead() {
    var s = stats();
    var head = $('#msgHead');
    if (!head) return;
    head.innerHTML =
      '<div class="mhead-left">' +
      '<div class="mtitle">消息与通知</div>' +
      '<div class="msub">' + Msg.convs.length + ' 个会话（' + s.unreadChat + ' 条未读） · 只含聊天软件和短信</div></div>' +
      '<div class="mhead-right">' +
      '<button class="ghost" id="msgRefresh">刷新</button></div>';

    var tabs = $('#msgTabs');
    if (tabs) {
      tabs.innerHTML =
        '<div class="mtabbar">' +
        tabBtn('chat', '聊天与短信') + tabBtn('notice', '手机推送通知') + tabBtn('phone', '电话与通讯录') +
        '</div><div class="mpills">' +
        pill(s.unreadChat, '未读消息', '#34d399') +
        pill(s.unreadNotice, '未读推送', '#f0b429') + pill(s.missed, '未接来电', '#f2657a') +
        '</div>';
    }
  }
  function tabBtn(k, label) {
    return '<button class="mtab' + (Msg.tab === k ? ' on' : '') + '" data-mtab="' + k + '">' + label + '</button>';
  }

  function renderChatPane() {
    var list = '';
    var appF = Msg.app;
    var kw = Msg.kw.toLowerCase();
    var convs = Msg.convs.filter(function (c) {
      if (appF !== 'all' && c.appKey !== appF) return false;
      if (!kw) return true;
      return (c.title + ' ' + (c.preview || '')).toLowerCase().indexOf(kw) >= 0;
    });
    list = convs.map(function (c) {
      return '<div class="mrow' + (Msg.cur === c.key ? ' on' : '') + '" data-conv="' + esc(c.key) + '">' +
        '<div class="mava app-' + esc(c.appKey || 'im') + '">' + esc(c.avatar || '·') + '</div>' +
        '<div class="mbinfo"><div class="mtop"><span class="mname">' + esc(c.title) + '</span>' +
        '<span class="mtime">' + hm(c.ts) + '</span></div>' +
        '<div class="mprev"><span class="mapp">' + esc(c.app) + '</span>' +
        esc(String(c.preview || '').slice(0, 40)) + '</div></div>' +
        (c.unread ? '<span class="mbadge">' + c.unread + '</span>' : '') + '</div>';
    }).join('') || '<div class="mempty">还没有聊天消息</div>';

    var cur = Msg.convs.filter(function (c) { return c.key === Msg.cur; })[0];
    var detail = '';
    if (!cur) {
      detail = '<div class="mempty big">左侧选一个会话</div>';
    } else {
      var msgs = cur.msgs.slice().sort(function (a, b) { return a.ts - b.ts; });
      detail =
        '<div class="mchathead"><div><div class="mchatname">' + esc(cur.title) + '</div>' +
        '<div class="mchatsub">' + esc(cur.app) + ' · 共 ' + msgs.length + ' 条</div></div>' +
        '<button class="ghost" data-mopen="1">手机打开</button></div>' +
        '<div class="mchat">' + msgs.map(function (m) {
          return '<div class="mbubble">' +
            (m.sender ? '<div class="msender">' + esc(m.sender) + '</div>' : '') +
            '<div class="mbubody">' + esc(m.body || '') + '</div>' +
            '<div class="mcopy" data-copy="' + esc(m.body || '') + '">复制</div></div>';
        }).join('') + '</div>' +
        '<div class="mquick">' + ['收到，谢谢', '稍后回电', '正在开会，稍后联系', '快递请放门口/驿站', '我马上到', '好的，没问题']
          .map(function (q) { return '<span class="mquickitem" data-quick="' + esc(q) + '">' + esc(q) + '</span>'; }).join('') +
        '</div>' +
        '<div class="mnote">这里是手机通知同步过来的内容，回复需要在手机上操作</div>' +
        '<div class="mcomposer"><input id="msgInput" placeholder="输入回复内容，按回车发送…" />' +
        '<button class="primary" id="msgSend">发送</button></div>';
    }

    return '<div class="mlist"><div class="msearch"><input id="msgSearch" placeholder="搜索会话、联系人、号码" value="' + esc(Msg.kw) + '" /></div>' +
      '<div class="mchips">' + APP.map(function (a) {
        return '<span class="mchip' + (Msg.app === a.key ? ' on' : '') + '" data-mapp="' + a.key + '">' + a.name + '</span>';
      }).join('') + '</div>' +
      '<div class="mcount">' + convs.length + ' 个会话</div>' +
      '<div class="mrows">' + list + '</div></div>' +
      '<div class="mdetail">' + detail + '</div>';
  }

  function renderNoticePane() {
    var kw = Msg.kw.toLowerCase();
    var list = (Msg.notices || []).filter(function (n) {
      if (Msg.hidden[n.id]) return false;
      if (Msg.cat !== 'all' && catKey(n.app, n.title + n.body) !== Msg.cat) return false;
      if (!kw) return true;
      return String((n.app || '') + (n.title || '') + (n.body || '')).toLowerCase().indexOf(kw) >= 0;
    }).sort(function (a, b) { return (b.ts || 0) - (a.ts || 0); });

    var rows = list.map(function (n) {
      return '<div class="mrow' + (Msg.curNotice === n.id ? ' on' : '') + '" data-notice="' + esc(n.id) + '">' +
        '<div class="mava">' + esc((n.app || '·').slice(0, 1)) + '</div>' +
        '<div class="mbinfo"><div class="mtop"><span class="mname">' + esc(n.app || '通知') + '</span>' +
        '<span class="mtime">' + hm(n.ts) + '</span></div>' +
        '<div class="mtitle2">' + esc(n.title || '') + '</div>' +
        '<div class="mprev">' + esc(String(n.body || '').slice(0, 60)) + '</div></div>' +
        (n.replyable ? '<div class="mcanreply">可回</div>' : '') + '</div>';
    }).join('') || '<div class="mempty">还没有推送通知</div>';

    var cur = (Msg.notices || []).filter(function (n) { return n.id === Msg.curNotice; })[0];
    var detail = cur
      ? '<div class="mcard"><div class="mcardhead">' +
        '<div class="mava big">' + esc((cur.app || '·').slice(0, 1)) + '</div>' +
        '<div><div class="mcardname">' + esc(cur.app || '通知') + '</div>' +
        '<div class="mchatsub">' + esc(cur.title || '') + '</div></div>' +
        '<div class="mtime">' + hm(cur.ts) + '</div></div>' +
        '<div class="mcardbody">' + esc(cur.body || '') + '</div>' +
        (cur.replyable
          ? '<div class="mreply">' +
            '<input id="msgReply" data-nkey="' + esc(cur.key || '') + '" data-nconv="' + esc(cur.conv || cur.app || '') + '"' +
            ' placeholder="回复 ' + esc(cur.conv || cur.app || '') + '，回车发送" />' +
            '<button class="ghost" id="msgReplySend" data-nkey="' + esc(cur.key || '') + '">发送</button>' +
            '</div>'
          : '<div class="mnoreply">这条通知不支持直接回复（应用没给回复入口）</div>') +
        '<div class="mcardops">' +
        '<button class="ghost" data-mopen="1">手机打开</button>' +
        '<button class="ghost" data-copy="' + esc(cur.body || '') + '">复制内容</button>' +
        '<button class="ghost" data-mhide="' + esc(cur.id) + '">清除此条</button>' +
        '</div></div>'
      : '<div class="mempty big">左侧选一条推送</div>';

    return '<div class="mlist"><div class="msearch"><input id="msgSearch" placeholder="搜索推送通知或验证码" value="' + esc(Msg.kw) + '" /></div>' +
      '<div class="mchips">' + NOTICE_CAT.map(function (c) {
        return '<span class="mchip' + (Msg.cat === c.key ? ' on' : '') + '" data-mcat="' + c.key + '">' + c.name + '</span>';
      }).join('') + '</div>' +
      '<div class="mcount">' + list.length + ' 条推送</div>' +
      '<div class="mrows">' + rows + '</div></div>' +
      '<div class="mdetail">' + detail + '</div>';
  }

  function renderPhonePane() {
    var f = Msg.callFilter;
    var calls = (Msg.calls || []).filter(function (c) {
      if (f === 'missed') return c.type === 3;
      if (f === 'in') return c.type === 1;
      if (f === 'out') return c.type === 2;
      return true;
    });
    var ckw = Msg.contactKw.toLowerCase();
    var contacts = (Msg.contacts || []).filter(function (c) {
      if (!ckw) return true;
      return String((c.name || '') + (c.number || '')).toLowerCase().indexOf(ckw) >= 0;
    });

    var callRows = calls.map(function (c) {
      var kind = c.type === 3 ? '未接' : c.type === 1 ? '呼入' : c.type === 2 ? '呼出' : '通话';
      return '<div class="callrow"><div class="callnum' + (c.type === 3 ? ' missed' : '') + '">' +
        esc(c.name || c.number || '未知') + '</div>' +
        '<div class="callmeta">' + kind + ' · ' + (c.duration || 0) + '秒</div>' +
        '<div class="calltime">' + hm(c.date) + '</div>' +
        '<div class="callops"><span data-copy="' + esc(c.number || '') + '">复制</span>' +
        '<span data-msmsto="' + esc(c.number || '') + '">短信</span>' +
        '<span data-mcall="' + esc(c.number || '') + '">呼叫</span></div></div>';
    }).join('') || '<div class="mempty">没有通话记录</div>';

    var contactRows = contacts.map(function (c) {
      return '<div class="ctrow"><div class="ctava">' + esc((c.name || '#').slice(0, 1)) + '</div>' +
        '<div class="ctbody"><div class="ctname">' + esc(c.name || '未命名') + '</div>' +
        '<div class="ctnum">' + esc(c.number || '') + '</div></div>' +
        '<div class="callops"><span data-copy="' + esc(c.number || '') + '">复制</span>' +
        '<span data-mcall="' + esc(c.number || '') + '">呼叫</span></div></div>';
    }).join('') || '<div class="mempty">没有通讯录（需要在手机上授权读取联系人）</div>';

    var keys = ['1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '0', '#'];
    var pad = keys.map(function (k) { return '<button class="dialkey" data-dial="' + k + '">' + k + '</button>'; }).join('');

    return '<div class="mphone">' +
      '<div class="mcol"><div class="mcolhead">通话记录 <span class="mchatsub">共 ' + (Msg.calls || []).length + ' 条</span></div>' +
      '<div class="mchips">' + [['all', '全部'], ['missed', '未接来电'], ['in', '呼入'], ['out', '呼出']]
        .map(function (x) {
          return '<span class="mchip' + (Msg.callFilter === x[0] ? ' on' : '') + '" data-mcallf="' + x[0] + '">' + x[1] + '</span>';
        }).join('') + '</div>' + '<div class="mscroll">' + callRows + '</div></div>' +

      '<div class="mcol"><div class="mcolhead">通讯录联系人 <span class="mchatsub">' + contacts.length + '</span></div>' +
      '<div class="msearch"><input id="ctSearch" placeholder="搜索姓名或手机号" value="' + esc(Msg.contactKw) + '" /></div>' +
      '<div class="mscroll">' + contactRows + '</div></div>' +

      '<div class="mcol narrow"><div class="mcolhead">拨号</div>' +
      '<div class="dialshow">' + esc(Msg.dial || '输入号码') + '</div>' +
      '<div class="dialpad">' + pad + '</div>' +
      '<div class="dialops"><button class="ghost" data-dialback="1">退格</button>' +
      '<button class="ghost" data-mcall="' + esc(Msg.dial) + '">呼叫</button></div>' +
      '<div class="mnote">通话要在手机上拨出，这里先把号码准备好</div></div>' +
      '</div>';
  }


  // 在电脑端直接回复手机上的通知：走通知自带的「回复」动作，手机不用亮屏
  function sendNoticeReply(key) {
    var box = $('#msgReply');
    var txt = box ? box.value.trim() : '';
    if (!key) { toast('这条通知没有回复入口'); return; }
    if (!txt) { toast('先写点什么'); return; }
    postApi('/api/phone/reply', { kind: 'notice', key: key, text: txt })
      .then(function (j) {
        if (j && j.ok) {
          if (box) box.value = '';
          toast('已回复');
        } else {
          toast((j && j.error) || '回复失败');
        }
      })
      .catch(function () { toast('回复失败'); });
  }

  function render() {
    renderHead();
    var body = $('#msgBody');
    if (!body) return;
    if (Msg.tab === 'chat') body.innerHTML = renderChatPane();
    else if (Msg.tab === 'notice') body.innerHTML = renderNoticePane();
    else body.innerHTML = renderPhonePane();
  }
  Msg.render = render;

  /* ---------------- 事件 ---------------- */

  function bind() {
    var panel = $('#msgPanel');
    if (!panel) return;
    panel.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && e.target && e.target.id === 'msgReply') {
        e.preventDefault();
        sendNoticeReply(e.target.getAttribute('data-nkey'));
      }
    });

    panel.addEventListener('click', function (e) {
      var t = e.target;
      var tab = t.closest('[data-mtab]');
      if (tab) { Msg.tab = tab.getAttribute('data-mtab'); render(); return; }
      if (t.closest('#msgRefresh')) { Msg.refresh(); return; }
      if (t.closest('[data-mopen]')) { toast('这一步要在手机上操作'); return; }

      var sendBtn = t.closest('#msgReplySend');
      if (sendBtn) { sendNoticeReply(sendBtn.getAttribute('data-nkey')); return; }

      if (t.closest('#msgSend')) {
        var box = $('#msgInput');
        var v = box ? box.value.trim() : '';
        if (!v) return;
        copy(v);
        box.value = '';
        toast('已复制，请在手机上粘贴发送');
        return;
      }

      var cp = t.closest('[data-copy]');
      if (cp) { copy(cp.getAttribute('data-copy')); return; }

      var hide = t.closest('[data-mhide]');
      if (hide) {
        Msg.hidden[hide.getAttribute('data-mhide')] = 1;
        Msg.curNotice = null;
        rescan(); render(); toast('已清除'); return;
      }

      var conv = t.closest('[data-conv]');
      if (conv) { Msg.cur = conv.getAttribute('data-conv'); render(); return; }

      var nt = t.closest('[data-notice]');
      if (nt) { Msg.curNotice = nt.getAttribute('data-notice'); render(); return; }

      var ap = t.closest('[data-mapp]');
      if (ap) { Msg.app = ap.getAttribute('data-mapp'); render(); return; }

      var ca = t.closest('[data-mcat]');
      if (ca) { Msg.cat = ca.getAttribute('data-mcat'); render(); return; }

      var cf = t.closest('[data-mcallf]');
      if (cf) { Msg.callFilter = cf.getAttribute('data-mcallf'); render(); return; }

      var qi = t.closest('[data-quick]');
      if (qi) { var inp = $('#msgInput'); if (inp) { inp.value = qi.getAttribute('data-quick'); inp.focus(); } return; }

      var dk = t.closest('[data-dial]');
      if (dk) { Msg.dial = (Msg.dial + dk.getAttribute('data-dial')).slice(0, 20); render(); return; }
      if (t.closest('[data-dialback]')) { Msg.dial = Msg.dial.slice(0, -1); render(); return; }
      if (t.closest('[data-mcall]')) { toast('拨号要在手机上执行'); return; }
      if (t.closest('[data-msmsto]')) { toast('发短信要在手机上执行'); return; }
    });

    panel.addEventListener('keydown', function (e) {
      if (e.target.id === 'msgInput' && e.key === 'Enter' && !e.shiftKey) {
        e.preventDefault();
        var btn = $('#msgSend');
        if (btn) btn.click();
      }
    });

    panel.addEventListener('input', function (e) {
      if (e.target.id === 'msgSearch') { Msg.kw = e.target.value.trim(); render(); }
      if (e.target.id === 'ctSearch') { Msg.contactKw = e.target.value.trim(); render(); }
    });
  }

  Msg.open = function () {
    if (window.SL && window.SL.showMsg) window.SL.showMsg();
    render();
    Msg.load();
  };

  document.addEventListener('DOMContentLoaded', function () { bind(); });
})();
