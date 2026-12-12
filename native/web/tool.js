'use strict';
/* 工具箱：文件管理 / 空间分析 / 重复文件 / 剪贴板历史 / 会话导出 */

(function () {
  var $ = function (s) {
    return document.querySelector(s);
  };
  var view = 'files';
  var curPath = '';
  var token = localStorage.getItem('steplink.token') || '';

  function esc(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }
  function size(n) {
    if (n < 1024) return n + ' B';
    if (n < 1048576) return (n / 1024).toFixed(1) + ' KB';
    if (n < 1073741824) return (n / 1048576).toFixed(1) + ' MB';
    return (n / 1073741824).toFixed(2) + ' GB';
  }
  function when(ms) {
    if (!ms) return '';
    var d = new Date(ms);
    return (
      d.getFullYear() +
      '-' +
      ('0' + (d.getMonth() + 1)).slice(-2) +
      '-' +
      ('0' + d.getDate()).slice(-2) +
      ' ' +
      ('0' + d.getHours()).slice(-2) +
      ':' +
      ('0' + d.getMinutes()).slice(-2)
    );
  }
  function toast(t) {
    var box = $('#toasts');
    var d = document.createElement('div');
    d.className = 'toast';
    d.textContent = t;
    box.appendChild(d);
    setTimeout(function () {
      d.remove();
    }, 1800);
  }
  function status(t) {
    $('#statusLeft').textContent = t;
  }
  function api(path, opt) {
    opt = opt || {};
    if (token) {
      opt.headers = Object.assign({}, opt.headers, { 'X-Token': token });
    }
    return fetch(path, opt).then(function (r) {
      var ct = r.headers.get('content-type') || '';
      if (ct.indexOf('json') >= 0) return r.json();
      return r.text();
    });
  }

  /* ---------- 文件管理 ---------- */
  function renderFiles() {
    status('加载中…');
    api('/api/fs/list?path=' + encodeURIComponent(curPath))
      .then(function (j) {
        if (!j.ok) {
          $('#tmain').innerHTML = '<div class="card">打不开：' + esc(j.error || '') + '</div>';
          return;
        }
        curPath = j.path;
        var html = '';
        html += '<div class="bar">';
        html += '<span class="crumb" data-path="">根目录</span>';
        if (j.path) html += ' / <b>' + esc(j.path) + '</b>';
        if (j.parent !== undefined && j.path.indexOf('/') >= 0) {
          html +=
            ' <button class="mini" data-go="' + esc(j.path.split('/').slice(0, -1).join('/')) + '">上一级</button>';
        }
        html += '<span class="spacer"></span>';
        html += '<button class="mini" id="btnMkdir">新建文件夹</button>';
        html += '<button class="mini" id="btnUpload">上传到此处</button>';
        html += '<input type="file" id="fileUp" hidden multiple />';
        html += '</div>';

        html += '<table class="fl"><thead><tr><th>名称</th><th>大小</th><th>修改时间</th><th>操作</th></tr></thead><tbody>';
        (j.entries || []).forEach(function (e) {
          html += '<tr>';
          html +=
            '<td><span class="nm ' +
            (e.isDir ? 'dir' : '') +
            '" data-path="' +
            esc(e.path) +
            '" data-dir="' +
            (e.isDir ? '1' : '0') +
            '">' +
            (e.isDir ? '📁 ' : '📄 ') +
            esc(e.name) +
            '</span></td>';
          html += '<td>' + (e.isDir ? '—' : size(e.size)) + '</td>';
          html += '<td>' + when(e.mtime) + '</td>';
          html += '<td class="ops">';
          if (!e.isDir) html += '<button class="mini" data-dl="' + esc(e.path) + '">下载</button>';
          html += '<button class="mini" data-rn="' + esc(e.path) + '">改名</button>';
          html += '<button class="mini" data-del="' + esc(e.path) + '">删除</button>';
          html += '</td></tr>';
        });
        if (!(j.entries || []).length) {
          html += '<tr><td colspan="4" class="sub">这个目录是空的</td></tr>';
        }
        html += '</tbody></table>';
        $('#tmain').innerHTML = html;
        status((j.entries || []).length + ' 项');

        var mk = $('#btnMkdir');
        if (mk)
          mk.addEventListener('click', function () {
            var n = prompt('新文件夹名字');
            if (!n) return;
            api('/api/fs/mkdir', {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({ path: (curPath ? curPath + '/' : '') + n }),
            }).then(function (r) {
              if (r.ok) {
                toast('已创建');
                renderFiles();
              } else toast(r.error || '创建失败');
            });
          });
        var up = $('#btnUpload');
        if (up)
          up.addEventListener('click', function () {
            $('#fileUp').click();
          });
        var fu = $('#fileUp');
        if (fu)
          fu.addEventListener('change', function () {
            var files = Array.prototype.slice.call(fu.files || []);
            if (!files.length) return;
            var i = 0;
            function next() {
              if (i >= files.length) {
                renderFiles();
                return;
              }
              var f = files[i++];
              status('上传中 ' + f.name + ' …');
              fetch(
                '/api/fs/upload?path=' +
                  encodeURIComponent(curPath) +
                  '&name=' +
                  encodeURIComponent(f.name),
                { method: 'POST', headers: token ? { 'X-Token': token } : {}, body: f }
              )
                .then(function (r) {
                  return r.json();
                })
                .then(function (r) {
                  if (!r.ok) toast(f.name + '：' + (r.error || '失败'));
                  next();
                })
                .catch(function () {
                  toast(f.name + '：上传失败');
                  next();
                });
            }
            next();
          });
      })
      .catch(function (e) {
        $('#tmain').innerHTML = '<div class="card">出错了：' + esc(e.message) + '</div>';
      });
  }

  /* ---------- 空间分析 ---------- */
  function renderSpace() {
    status('扫描中…');
    api('/api/space').then(function (j) {
      if (!j.ok) return;
      var max = Math.max.apply(
        null,
        (j.dirs || []).map(function (d) {
          return d.size;
        }).concat([1])
      );
      var html = '<div class="card"><div class="big">' + size(j.total) + '</div><div class="sub">已扫描 ' + j.scanned + ' 个文件' + (j.truncated ? '（已达上限）' : '') + '</div></div>';
      html += '<div class="card"><div class="sub" style="margin-bottom:8px">各目录占用</div>';
      (j.dirs || []).forEach(function (d) {
        html +=
          '<div class="rowb"><span>' +
          esc(d.name) +
          '<span class="sub"> · ' +
          d.files +
          ' 个文件</span></span><span class="mono2">' +
          size(d.size) +
          '</span></div>';
        html += '<div class="meter"><i style="width:' + Math.max(1, (d.size / max) * 100) + '%"></i></div>';
      });
      html += '</div>';
      html += '<div class="card"><div class="sub" style="margin-bottom:8px">最大的文件</div>';
      (j.largest || []).forEach(function (f) {
        html +=
          '<div class="rowb"><span class="mono2">' + esc(f.path) + '</span><span class="mono2">' + size(f.size) + '</span></div>';
      });
      html += '</div>';
      $('#tmain').innerHTML = html;
      status('扫描完成');
    });
  }

  /* ---------- 重复文件 ---------- */
  function renderDupes() {
    status('按内容比对中…');
    api('/api/dupes').then(function (j) {
      if (!j.ok) return;
      var html =
        '<div class="card"><div class="big">可释放 ' +
        size(j.wasted || 0) +
        '</div><div class="sub">' +
        (j.groups || []).length +
        ' 组重复 · 扫描 ' +
        j.scanned +
        ' 个文件</div></div>';
      (j.groups || []).forEach(function (g) {
        html += '<div class="card"><div class="sub">' + g.count + ' 份相同文件 · 每份 ' + size(g.size) + '</div>';
        g.files.forEach(function (f) {
          html += '<div class="rowb"><span class="mono2">' + esc(f) + '</span></div>';
        });
        html += '</div>';
      });
      if (!(j.groups || []).length) {
        html += '<div class="card sub">没找到重复文件。</div>';
      }
      $('#tmain').innerHTML = html;
      status('比对完成');
    });
  }

  /* ---------- 剪贴板历史 ---------- */
  function renderClip(q) {
    api('/api/clip?q=' + encodeURIComponent(q || '')).then(function (j) {
      var html =
        '<div class="bar"><input id="clipQ" class="search" style="max-width:280px" placeholder="搜索剪贴板内容" value="' +
        esc(q || '') +
        '" /></div>';
      if (!(j.items || []).length) {
        html += '<div class="card sub">还没有记录。电脑上点「发剪贴板」，或手机上发剪贴板，就会出现在这里。</div>';
      }
      (j.items || []).forEach(function (it) {
        html +=
          '<div class="clipitem"><div class="sub">' +
          when(it.ts) +
          ' · 来自 ' +
          esc(it.from || '未知') +
          '</div><pre>' +
          esc(it.body) +
          '</pre><button class="mini" data-copy="' +
          esc(it.body) +
          '">复制</button></div>';
      });
      $('#tmain').innerHTML = html;
      var inp = $('#clipQ');
      if (inp)
        inp.addEventListener('keydown', function (e) {
          if (e.key === 'Enter') renderClip(inp.value.trim());
        });
      status((j.items || []).length + ' 条记录');
    });
  }

  /* ---------- 会话导出 ---------- */
  function renderExport() {
    $('#tmain').innerHTML =
      '<div class="card"><div class="sub" style="margin-bottom:10px">把最近的会话导出成 Markdown，直接下载。</div>' +
      '<div class="bar"><input id="peerQ" class="search" style="max-width:240px" placeholder="只看某台设备（可留空）" />' +
      '<button class="mini primary" id="btnExp">导出</button></div>' +
      '<div class="sub">导出的是本机保存的最近 300 条记录。</div></div>';
    status('就绪');
    $('#btnExp').addEventListener('click', function () {
      var peer = $('#peerQ').value.trim();
      var url = '/api/export?peer=' + encodeURIComponent(peer) + (token ? '&token=' + encodeURIComponent(token) : '');
      window.location.href = url;
      toast('开始导出');
    });
  }

  /* ---------- 事件 ---------- */
  function switchView(v) {
    view = v;
    document.querySelectorAll('.tside .tab').forEach(function (t) {
      t.classList.toggle('on', t.getAttribute('data-view') === v);
    });
    if (v === 'files') renderFiles();
    else if (v === 'space') renderSpace();
    else if (v === 'dupes') renderDupes();
    else if (v === 'clip') renderClip('');
    else renderExport();
  }

  document.addEventListener('click', function (e) {
    var tab = e.target.closest('.tside .tab');
    if (tab) return switchView(tab.getAttribute('data-view'));

    var cand = e.target.closest('[data-copy]');
    if (cand) {
      navigator.clipboard.writeText(cand.getAttribute('data-copy')).then(function () {
        toast('已复制');
      });
      return;
    }
    var go = e.target.closest('[data-go]');
    if (go) {
      curPath = go.getAttribute('data-go');
      return renderFiles();
    }
    var nm = e.target.closest('.nm');
    if (nm) {
      if (nm.getAttribute('data-dir') === '1') {
        curPath = nm.getAttribute('data-path');
        renderFiles();
      }
      return;
    }
    var dl = e.target.closest('[data-dl]');
    if (dl) {
      var p = dl.getAttribute('data-dl');
      window.location.href = '/api/fs/download?path=' + encodeURIComponent(p) + (token ? '&token=' + encodeURIComponent(token) : '');
      return;
    }
    var rn = e.target.closest('[data-rn]');
    if (rn) {
      var from = rn.getAttribute('data-rn');
      var to = prompt('新名字', from.split('/').pop());
      if (!to) return;
      api('/api/fs/rename', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ path: from, to: to }),
      }).then(function (r) {
        if (r.ok) {
          toast('已改名');
          renderFiles();
        } else toast(r.error || '失败');
      });
      return;
    }
    var del = e.target.closest('[data-del]');
    if (del) {
      var dp = del.getAttribute('data-del');
      if (!confirm('确认删除 ' + dp + ' ？删了就找不回来了')) return;
      api('/api/fs/delete', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ path: dp, confirm: true }),
      }).then(function (r) {
        if (r.ok) {
          toast('已删除');
          renderFiles();
        } else toast(r.error || '失败');
      });
    }
  });

  document.addEventListener('DOMContentLoaded', function () {
    fetch('/api/info')
      .then(function (r) {
        return r.json();
      })
      .then(function (j) {
        $('#roomChip').textContent = j.room;
        $('#verText').textContent = 'v' + j.version;
      })
      .catch(function () {});
    switchView('files');
  });
})();
