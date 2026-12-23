(function () {
  'use strict';

  var nav = document.getElementById('nav');
  var frame = document.getElementById('page-frame');
  var empty = document.getElementById('empty');
  var pages = [];
  var activeEntry = null;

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
      postToHost(data);
    } else if (data.type === 'shell.ready') {
      postToHost(data);
    }
  });

  function openPage(entry, button) {
    activeEntry = entry;
    var items = document.querySelectorAll('.nav-item');
    for (var i = 0; i < items.length; i++) {
      items[i].classList.remove('active');
    }
    if (button) {
      button.classList.add('active');
    }
    empty.classList.add('hidden');
    var page = entry.page || {};
    var entryPath = (page.entry || 'index.html').replace(/^\/+/, '');
    frame.src = 'https://keel.local/ui/' + encodeURIComponent(entry.pluginId) + '/' + entryPath;
    frame.classList.remove('hidden');
  }

  function render() {
    nav.innerHTML = '';
    if (!pages.length) {
      empty.textContent = 'No UI pages registered';
      empty.classList.remove('hidden');
      frame.classList.add('hidden');
      return;
    }
    pages.forEach(function (entry) {
      var button = document.createElement('button');
      button.className = 'nav-item';
      button.textContent = (entry.page && entry.page.title) || entry.page.id;
      button.addEventListener('click', function () {
        openPage(entry, button);
      });
      nav.appendChild(button);
    });
    openPage(pages[0], nav.firstChild);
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
      } else if (data.type === 'reply') {
        if (frame.contentWindow) {
          frame.contentWindow.postMessage(data, '*');
        }
      }
    });
  }

  postToHost({ keelUi: 1, type: 'shell.ready', id: 0, payload: '' });
})();
