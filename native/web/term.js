/* 终端：在本机直接跑命令，输出实时刷出来 */
(function () {
  var T = {
    open: false,
    jobId: '',
    offset: 0,
    timer: null,
    jobs: [],
  };

  function el(tag, cls, text) {
    var d = document.createElement(tag);
    if (cls) d.className = cls;
    if (text != null) d.textContent = text;
    return d;
  }

  function token() {
    try {
      return localStorage.getItem('token') || '';
    } catch (e) {
      return '';
    }
  }

  function build() {
    if (T.root) return;
    var mask = el('div', 'term-mask');
    mask.id = 'termMask';
    var win = el('div', 'term-win');

    var head = el('div', 'term-head');
    head.appendChild(el('div', 'term-title', '终端 · 在本机执行命令'));
    var tools = el('div', 'term-headtools');
    var hisBtn = el('button', 'ghost', '历史');
    var clearBtn = el('button', 'ghost', '清屏');
    var closeBtn = el('button', 'ghost', '关闭');
    tools.appendChild(hisBtn);
    tools.appendChild(clearBtn);
    tools.appendChild(closeBtn);
    head.appendChild(tools);
    win.appendChild(head);

    var hist = el('div', 'term-hist');
    hist.id = 'termHist';
    hist.hidden = true;
    win.appendChild(hist);

    var out = el('div', 'term-out');
    out.id = 'termOut';
    win.appendChild(out);

    var bar = el('div', 'term-bar');
    var prompt = el('span', 'term-prompt', '$');
    var input = el('input', 'term-input');
    input.id = 'termInput';
    input.placeholder = '输入命令，回车执行：例如 ipconfig /all  或  curl -I https://www.baidu.com';
    var cwdIn = el('input', 'term-cwd');
    cwdIn.id = 'termCwd';
    cwdIn.placeholder = '工作目录（可空）';
    var runBtn = el('button', 'primary', '运行');
    var stopBtn = el('button', 'ghost', '停止');
    stopBtn.id = 'termStop';
    bar.appendChild(prompt);
    bar.appendChild(input);
    bar.appendChild(cwdIn);
    bar.appendChild(runBtn);
    bar.appendChild(stopBtn);
    win.appendChild(bar);

    mask.appendChild(win);
    document.body.appendChild(mask);
    T.root = mask;
    T.out = out;
    T.input = input;
    T.cwd = cwdIn;
    T.hist = hist;
    T.stopBtn = stopBtn;

    closeBtn.onclick = close;
    mask.addEventListener('click', function (e) {
      if (e.target === mask) close();
    });
    clearBtn.onclick = function () {
      out.innerHTML = '';
    };
    hisBtn.onclick = function () {
      hist.hidden = !hist.hidden;
      if (!hist.hidden) loadJobs();
    };
    runBtn.onclick = run;
    stopBtn.onclick = stop;
    input.addEventListener('keydown', function (e) {
      if (e.key === 'Enter') {
        e.preventDefault();
        run();
      }
    });
    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape' && T.open) close();
    });
  }

  function write(text, cls) {
    var line = el('div', 'term-line' + (cls ? ' ' + cls : ''), text);
    T.out.appendChild(line);
    T.out.scrollTop = T.out.scrollHeight;
  }

  function api(url, opt) {
    var o = opt || {};
    o.headers = o.headers || {};
    if (token()) o.headers['X-Token'] = token();
    return fetch(url, o).then(function (r) {
      return r.json();
    });
  }

  function run() {
    var cmd = String(T.input.value || '').trim();
    if (!cmd) return;
    var cwd = String(T.cwd.value || '').trim();
    write('> ' + cmd, 'cmd');
    T.input.value = '';
    T.jobId = '';
    T.offset = 0;
    // 以 ai: 开头就交给本机 openclaw 去想，不当 shell 命令跑
    if (/^\s*(ai|问|让ai)[:：]/i.test(cmd)) {
      askAI(cmd.replace(/^\s*(ai|问|让ai)[:：]/i, '').trim());
      return;
    }
    fetch('/api/shell/run', {
      method: 'POST',
      headers: withToken({ 'Content-Type': 'application/json' }),
      body: JSON.stringify({ cmd: cmd, cwd: cwd }),
    })
      .then(function (r) {
        return r.json();
      })
      .then(function (j) {
        if (!j || !j.ok) {
          write((j && j.error) || '执行失败', 'err');
          return;
        }
        if (j.out) {
          write(j.out.replace(/\s+$/, ''));
          T.offset = j.out.length;
        }
        T.jobId = j.job.id;
        if (j.job.status === 'running') {
          T.stopBtn.disabled = false;
          poll();
        } else {
          write('（' + statusText(j.job) + '）', j.job.status === 'done' ? 'ok' : 'err');
        }
      })
      .catch(function () {
        write('请求失败，电脑端是不是没开？', 'err');
      });
  }

  function askAI(text) {
    if (!text) return;
    write('（交给本机 openclaw 处理中……）', 'ok');
    fetch('/api/brain/chat', {
      method: 'POST',
      headers: withToken({ 'Content-Type': 'application/json' }),
      body: JSON.stringify({ text: text }),
    })
      .then(function (r) {
        return r.json();
      })
      .then(function (j) {
        if (j && j.ok) {
          write(j.reply || '（没有返回内容）');
          return;
        }
        if (j && j.needKey) {
          write('还没填模型 API Key，去「设置 → 电脑大脑」填一下。', 'err');
          return;
        }
        write((j && j.error) || '没跑通', 'err');
      })
      .catch(function () {
        write('请求失败，电脑端是不是没开？', 'err');
      });
  }

  function withToken(h) {
    if (token()) h['X-Token'] = token();
    return h;
  }

  function statusText(job) {
    if (job.status === 'done') return '完成';
    if (job.status === 'running') return '运行中';
    if (job.status === 'killed') return '已停止';
    if (job.status === 'timeout') return '超时停止';
    return '失败，退出码 ' + job.exit;
  }

  function poll() {
    if (T.timer) clearTimeout(T.timer);
    if (!T.jobId) return;
    T.timer = setTimeout(function () {
      fetch('/api/shell/job?id=' + encodeURIComponent(T.jobId) + '&since=' + T.offset, {
        headers: withToken({}),
      })
        .then(function (r) {
          return r.json();
        })
        .then(function (j) {
          if (!j || !j.ok) return;
          if (j.out) {
            write(j.out.replace(/\s+$/, ''));
            T.offset = j.offset;
          }
          if (j.job.status === 'running') {
            poll();
          } else {
            write('（' + statusText(j.job) + '）', j.job.status === 'done' ? 'ok' : 'err');
            T.stopBtn.disabled = true;
          }
        })
        .catch(function () {
          poll();
        });
    }, 700);
  }

  function stop() {
    if (!T.jobId) return;
    fetch('/api/shell/stop', {
      method: 'POST',
      headers: withToken({ 'Content-Type': 'application/json' }),
      body: JSON.stringify({ id: T.jobId }),
    });
  }

  function loadJobs() {
    fetch('/api/shell/jobs?n=15', { headers: withToken({}) })
      .then(function (r) {
        return r.json();
      })
      .then(function (j) {
        if (!j || !j.ok) return;
        T.hist.innerHTML = '';
        if (!j.jobs || !j.jobs.length) {
          T.hist.appendChild(el('div', 'term-histempty', '还没有执行过命令'));
          return;
        }
        j.jobs.forEach(function (job) {
          var row = el('div', 'term-histrow');
          row.appendChild(el('span', 'term-hstatus ' + job.status, job.status === 'done' ? '✓' : '·'));
          var c = el('span', 'term-hcmd', job.cmd);
          c.title = job.cmd;
          row.appendChild(c);
          row.appendChild(el('span', 'term-htime', new Date(job.startedAt).toLocaleTimeString()));
          row.onclick = function () {
            T.input.value = job.cmd;
            T.input.focus();
          };
          T.hist.appendChild(row);
        });
      });
  }

  function close() {
    if (!T.root) return;
    T.root.classList.remove('on');
    T.open = false;
    if (T.timer) clearTimeout(T.timer);
    T.jobId = '';
  }

  function open() {
    build();
    T.root.classList.add('on');
    T.open = true;
    setTimeout(function () {
      T.input.focus();
    }, 30);
  }

  window.Term = { open: open, close: close };
})();
