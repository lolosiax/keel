(function () {
  'use strict';

  var nav = document.getElementById('nav');
  var exitButton = document.getElementById('exit-button');
  var pagesContainer = document.getElementById('pages');
  var empty = document.getElementById('empty');
  var pages = [];
  // 每个插件页面只创建一次 iframe，切页只切换显隐，保留 Compose / 字体加载后的状态。
  var frames = new Map();
  var navButtons = new Map();
  var pendingNavigate = null;
  var activeKey = null;
  // 不同 iframe 的 RPC id 各自从 1 开始，壳统一换成全局唯一的 id 并记住来源窗口。
  var pending = new Map();
  var nextOuterId = 1;

  function postToHost(envelope) {
    if (window.chrome && window.chrome.webview) {
      window.chrome.webview.postMessage(JSON.stringify(envelope));
    }
  }

  function decodeBase64(text) {
    var binary = atob(text || '');
    var bytes = new Uint8Array(binary.length);
    for (var i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  }

  function pageKey(entry) {
    var page = (entry && entry.page) || {};
    return (entry.pluginId || '') + '/' + (page.id || '');
  }

  // iframe 内的 wasm 页面经 parent.postMessage 发来外层信封，壳只做转发。
  window.addEventListener('message', function (event) {
    var data = event.data;
    if (typeof data === 'string') {
      try {
        data = JSON.parse(data);
      } catch (e) {
        return;
      }
    }
    if (!data || typeof data !== 'object' || data.keelUi !== 1) {
      return;
    }
    if (data.type === 'rpc') {
      var outerId = nextOuterId++;
      pending.set(outerId, { source: event.source, id: data.id });
      postToHost({
        keelUi: 1,
        type: 'rpc',
        id: outerId,
        payload: data.payload || ''
      });
    } else if (data.type === 'shell.ready') {
      postToHost(data);
    }
  });

  function ensureFrame(entry) {
    var key = pageKey(entry);
    var record = frames.get(key);
    if (record) return record;

    var page = entry.page || {};
    var entryPath = (page.entry || 'index.html').replace(/^\/+/, '');
    var frame = document.createElement('iframe');
    frame.className = 'page-frame hidden';
    frame.title = page.title || page.id || key;
    frame.src = 'https://keel.local/ui/' + encodeURIComponent(entry.pluginId) + '/' + entryPath;
    pagesContainer.appendChild(frame);

    record = { frame: frame, entry: entry };
    frames.set(key, record);
    return record;
  }

  function openPage(entry, button) {
    var key = pageKey(entry);
    activeKey = key;
    var items = document.querySelectorAll('.nav-item');
    for (var i = 0; i < items.length; i++) {
      items[i].classList.remove('active');
    }
    if (button) {
      button.classList.add('active');
    }
    empty.classList.add('hidden');

    frames.forEach(function (record) {
      record.frame.classList.add('hidden');
    });
    var record = ensureFrame(entry);
    record.frame.classList.remove('hidden');
  }

  function findPage(pluginId, pageId) {
    for (var i = 0; i < pages.length; i++) {
      var entry = pages[i];
      var page = entry.page || {};
      if ((entry.pluginId || '') === pluginId && (page.id || '') === pageId) {
        return entry;
      }
    }
    return null;
  }

  function render() {
    nav.innerHTML = '';
    navButtons = new Map();
    if (!pages.length) {
      empty.textContent = 'No UI pages registered';
      empty.classList.remove('hidden');
      pagesContainer.classList.add('hidden');
      return;
    }
    pagesContainer.classList.remove('hidden');
    var activeButton = null;
    var activeEntry = null;
    pages.forEach(function (entry) {
      var button = document.createElement('button');
      button.className = 'nav-item';
      var page = entry.page || {};
      button.textContent = page.title || page.id;
      button.addEventListener('click', function () {
        openPage(entry, button);
      });
      nav.appendChild(button);
      navButtons.set(pageKey(entry), button);
      if (pageKey(entry) === activeKey) {
        activeButton = button;
        activeEntry = entry;
      }
    });
    if (pendingNavigate) {
      var target = findPage(pendingNavigate.pluginId, pendingNavigate.pageId);
      pendingNavigate = null;
      if (target) {
        activeEntry = target;
        activeButton = navButtons.get(pageKey(target)) || null;
      }
    }
    if (!activeEntry) {
      activeEntry = pages[0];
      activeButton = nav.firstChild;
    }
    openPage(activeEntry, activeButton);
  }

  if (window.chrome && window.chrome.webview) {
    window.chrome.webview.addEventListener('message', function (event) {
      var data = event.data;
      if (typeof data === 'string') {
        try {
          data = JSON.parse(data);
        } catch (e) {
          return;
        }
      }
      if (!data || typeof data !== 'object' || data.keelUi !== 1) {
        return;
      }
      if (data.type === 'shell.pages') {
        try {
          var text = new TextDecoder().decode(decodeBase64(data.payload));
          var reply = JSON.parse(text);
          pages = reply.pages || [];
          render();
        } catch (e) {
          empty.textContent = 'Invalid page list: ' + e.message;
          empty.classList.remove('hidden');
        }
      } else if (data.type === 'shell.navigate') {
        // 插件（例如 VRC Panel 轮盘）请求切到某个插件的某个页面；壳只切 iframe 显隐，不重载页面。
        var request = { pluginId: data.pluginId || '', pageId: data.pageId || '' };
        var target = findPage(request.pluginId, request.pageId);
        if (target) {
          openPage(target, navButtons.get(pageKey(target)) || null);
        } else if (!pages.length) {
          pendingNavigate = request;
        }
      } else if (data.type === 'reply') {
        var route = pending.get(data.id);
        if (!route) return;
        pending.delete(data.id);
        var replyEnvelope = {};
        for (var key in data) {
          if (Object.prototype.hasOwnProperty.call(data, key)) {
            replyEnvelope[key] = data[key];
          }
        }
        replyEnvelope.id = route.id;
        if (route.source && route.source.postMessage) {
          route.source.postMessage(replyEnvelope, '*');
        }
      }
    });
  }

  if (exitButton) {
    exitButton.addEventListener('click', function () {
      if (exitButton.disabled) return;
      exitButton.disabled = true;
      exitButton.textContent = '正在退出…';
      postToHost({ keelUi: 1, type: 'shell.exit', id: 0, payload: '' });
    });
  }

  postToHost({ keelUi: 1, type: 'shell.ready', id: 0, payload: '' });
})();
