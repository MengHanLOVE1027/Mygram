/* Mygram Admin Console — vanilla JS, no external dependencies */
(function () {
  'use strict';

  const app = document.getElementById('app');
  const modalRoot = document.getElementById('modal-root');
  const toastRoot = document.getElementById('toast-root');

  const ICONS = {
    grid: '<rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/>',
    users: '<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M22 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>',
    chat: '<path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/><path d="M8 9h8"/><path d="M8 13h5"/>',
    image: '<rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="8.5" cy="8.5" r="1.5"/><path d="M21 15l-5-5L5 21"/>',
    rocket: '<path d="M4.5 16.5c-1.5 1.26-2 5-2 5s3.74-.5 5-2c.71-.84.7-2.13-.09-2.91a2.18 2.18 0 0 0-2.91-.09z"/><path d="M12 15l-3-3a22 22 0 0 1 2-3.95A12.88 12.88 0 0 1 22 2c0 2.72-.78 7.5-6 11a22.35 22.35 0 0 1-4 2z"/><path d="M9 12H4s.55-3.03 2-4c1.62-1.08 5 0 5 0"/><path d="M12 15v5s3.03-.55 4-2c1.08-1.62 0-5 0-5"/>',
    scroll: '<path d="M8 21h12a2 2 0 0 0 2-2v-2H10v2a2 2 0 1 1-4 0V5a2 2 0 1 0-4 0v3h4"/><path d="M19 17V5a2 2 0 0 0-2-2H4"/><path d="M15 8h-5"/><path d="M15 12h-5"/>',
    settings: '<circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/>',
    logout: '<path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><path d="M16 17l5-5-5-5"/><path d="M21 12H9"/>',
    menu: '<path d="M3 6h18"/><path d="M3 12h18"/><path d="M3 18h18"/>',
    refresh: '<path d="M21 12a9 9 0 1 1-2.64-6.36"/><path d="M21 3v6h-6"/>',
    search: '<circle cx="11" cy="11" r="7"/><path d="M21 21l-4.3-4.3"/>',
    x: '<path d="M18 6L6 18"/><path d="M6 6l12 12"/>',
    back: '<path d="M19 12H5"/><path d="M12 19l-7-7 7-7"/>',
    download: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><path d="M7 10l5 5 5-5"/><path d="M12 15V3"/>',
    trash: '<path d="M3 6h18"/><path d="M8 6V4a1 1 0 0 1 1-1h6a1 1 0 0 1 1 1v2"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/>',
    edit: '<path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4z"/>',
    restore: '<path d="M3 12a9 9 0 1 0 3-6.7L3 8"/><path d="M3 3v5h5"/>',
    plus: '<path d="M12 5v14"/><path d="M5 12h14"/>',
    play: '<polygon points="6 4 20 12 6 20 6 4"/>',
    file: '<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/>',
    music: '<path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/>',
    video: '<polygon points="23 7 16 12 23 17 23 7"/><rect x="1" y="5" width="15" height="14" rx="2"/>',
    shield: '<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/>',
    upload: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><path d="M17 8l-5-5-5 5"/><path d="M12 3v12"/>',
    eye: '<path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/>',
    lock: '<rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/>',
    folder: '<path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z"/>',
    clock: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>'
  };

  function icon(name, size) {
    const s = size || 16;
    return '<svg width="' + s + '" height="' + s + '" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' + (ICONS[name] || '') + '</svg>';
  }

  const S = {
    token: localStorage.getItem('mygram_admin_token') || '',
    user: null,
    view: 'overview',
    chatId: null,
    loading: false,
    error: '',
    serverTls: false,
    overview: null,
    users: [],
    usersQ: '',
    usersOffset: 0,
    chats: [],
    chatTotal: 0,
    chatKind: '',
    chatQ: '',
    chatOffset: 0,
    chatDetail: null,
    chatMessages: [],
    chatMsgQ: '',
    chatHasMore: false,
    chatMsgTotal: 0,
    media: [],
    mediaTotal: 0,
    mediaKind: '',
    mediaQ: '',
    mediaOffset: 0,
    logs: [],
    logsTotal: 0,
    logsAction: '',
    logsOffset: 0,
    versions: [],
    settings: null,
    sidebarOpen: false,
    upload: { file: null, busy: false, progress: 0 }
  };
  try {
    S.user = JSON.parse(localStorage.getItem('mygram_admin_user') || 'null');
  } catch (e) { S.user = null; }

  let pendingConfirm = null;
  let loginErrorText = '';
  const debounceTimers = {};

  function protectedText(v) {
    if (typeof v === 'string' && v.indexOf('mg1:') === 0) return '端到端加密内容（服务端不可解密）';
    return v;
  }

  function esc(v) {
    return String(v == null ? '' : v).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function escAttr(v) { return esc(v); }
  function fmtBytes(n) {
    n = Number(n || 0);
    if (n < 1024) return n + ' B';
    if (n < 1048576) return (n / 1024).toFixed(1) + ' KB';
    if (n < 1073741824) return (n / 1048576).toFixed(1) + ' MB';
    return (n / 1073741824).toFixed(2) + ' GB';
  }
  function pad2(n) { return n < 10 ? '0' + n : '' + n; }
  function fmtDate(ms) {
    if (!ms) return '—';
    const d = new Date(Number(ms));
    if (isNaN(d.getTime())) return '—';
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes());
  }
  function fmtFullDate(ms) {
    if (!ms) return '—';
    const d = new Date(Number(ms));
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
  }
  function timeAgo(ms) {
    if (!ms) return '—';
    const diff = Date.now() - Number(ms);
    if (diff < 0) return fmtDate(ms);
    if (diff < 60000) return '刚刚';
    if (diff < 3600000) return Math.floor(diff / 60000) + ' 分钟前';
    if (diff < 86400000) return Math.floor(diff / 3600000) + ' 小时前';
    if (diff < 86400000 * 7) return Math.floor(diff / 86400000) + ' 天前';
    return fmtDate(ms);
  }
  function fmtDuration(sec) {
    sec = Number(sec || 0);
    if (!sec) return '';
    const m = Math.floor(sec / 60);
    const s = Math.floor(sec % 60);
    return pad2(m) + ':' + pad2(s);
  }
  function initials(name) {
    const t = String(name || '').trim().replace(/^@/, '');
    if (!t) return 'M';
    return Array.from(t)[0].toUpperCase();
  }
  function avClass(id) { return 'c' + ((Math.abs(Number(id || 0)) % 6) + 1); }
  function avatar(name, id, cls) {
    return '<span class="avatar ' + avClass(id) + (cls ? ' ' + cls : '') + '">' + esc(initials(name)) + '</span>';
  }
  function kindLabel(kind) {
    return kind === 'dm' ? '私聊' : kind === 'group' ? '群组' : kind === 'channel' ? '频道' : kind || '未知';
  }
  function kindPill(kind) {
    const cls = kind === 'dm' ? 'slate' : kind === 'group' ? 'clay' : 'green';
    const ic = kind === 'dm' ? 'users' : kind === 'group' ? 'users' : 'chat';
    return '<span class="pill ' + cls + '">' + icon(ic, 11) + kindLabel(kind) + '</span>';
  }
  function rolePill(role) {
    if (role === 'owner') return '<span class="pill amber">群主</span>';
    if (role === 'admin') return '<span class="pill slate">管理员</span>';
    return '<span class="pill gray">成员</span>';
  }
  function mediaIconName(mime) {
    if (!mime) return 'file';
    if (mime.indexOf('image/') === 0) return 'image';
    if (mime.indexOf('video/') === 0) return 'video';
    if (mime.indexOf('audio/') === 0 || mime.indexOf('application/ogg') === 0) return 'music';
    return 'file';
  }
  function toast(msg, type) {
    const el = document.createElement('div');
    el.className = 'toast' + (type === 'error' ? ' error' : '');
    el.textContent = msg;
    toastRoot.appendChild(el);
    setTimeout(function () { el.remove(); }, 3600);
  }
  function debounce(key, fn, ms) {
    clearTimeout(debounceTimers[key]);
    debounceTimers[key] = setTimeout(fn, ms || 320);
  }

  async function api(path, opts) {
    opts = opts || {};
    const options = { method: opts.method || 'GET', headers: {} };
    if (S.token) options.headers.Authorization = 'Bearer ' + S.token;
    if (opts.body !== undefined) {
      options.headers['Content-Type'] = 'application/json';
      options.body = JSON.stringify(opts.body);
    }
    let res;
    try {
      res = await fetch('/api/v1' + path, options);
    } catch (e) {
      const err = new Error('无法连接服务器');
      err.status = 0;
      throw err;
    }
    if (res.status === 401 && !opts.noAuthRedirect) {
      clearSession();
      renderLogin('登录已过期，请重新登录');
      const err = new Error('登录已失效');
      err.status = 401;
      throw err;
    }
    if (!res.ok) {
      let message = '请求失败（' + res.status + '）';
      try {
        const j = await res.json();
        if (j && j.error && typeof j.error === 'object' && j.error.message) message = j.error.message;
        else if (j && typeof j.error === 'string') message = j.error;
      } catch (e) { /* ignore */ }
      const err = new Error(message);
      err.status = res.status;
      throw err;
    }
    const ct = res.headers.get('content-type') || '';
    if (ct.indexOf('json') >= 0) return res.json();
    return res.text();
  }
  function clearSession() {
    S.token = '';
    S.user = null;
    localStorage.removeItem('mygram_admin_token');
    localStorage.removeItem('mygram_admin_user');
  }
  function saveSession(token, user) {
    S.token = token;
    S.user = user;
    localStorage.setItem('mygram_admin_token', token);
    localStorage.setItem('mygram_admin_user', JSON.stringify(user));
  }
  async function logout() {
    clearSession();
    modalRoot.innerHTML = '';
    S.overview = null; S.users = []; S.chats = []; S.chatDetail = null; S.chatMessages = [];
    if (location.hash && location.hash !== '#overview') {
      history.replaceState(null, '', '#overview');
    }
    renderLogin();
  }

  /* ---------- Login / denied ---------- */
  function renderLogin(errorText) {
    loginErrorText = errorText || loginErrorText || '';
    app.innerHTML =
      '<div class="login-wrap">' +
        '<section class="login-brand">' +
          '<div class="brand-mark"><span class="brand-glyph">M</span><span>MYGRAM</span></div>' +
          '<div class="login-hero">' +
            '<h1>把每一段对话，<br><em>妥善收好。</em></h1>' +
            '<p>Mygram 自托管聊天服务的控制台。管理成员与权限、审阅群组与频道、清理媒体文件，并发布应用更新。</p>' +
          '</div>' +
          '<div class="login-meta">' +
            '<div><span>服务</span><strong>Mygram Private Server</strong></div>' +
            '<div><span>传输</span><strong>TLS 加密通道 · 证书固定</strong></div>' +
            '<div><span>权限</span><strong>仅管理员可进入</strong></div>' +
          '</div>' +
        '</section>' +
        '<section class="login-panel">' +
          '<div class="login-card">' +
            '<div class="eyebrow">Administrator Access</div>' +
            '<h2>登录控制台</h2>' +
            '<p class="sub">使用已设置为管理员的 Mygram 账号登录。支持用户名、邮箱或手机号。</p>' +
            '<div class="login-error' + (loginErrorText ? ' show' : '') + '" id="login-error">' + esc(loginErrorText) + '</div>' +
            '<form data-form="login" autocomplete="on">' +
              '<div class="field">' +
                '<label for="login-id">账号</label>' +
                '<input class="input" id="login-id" name="identifier" type="text" placeholder="用户名 / 邮箱 / 手机号" autocomplete="username" required autofocus>' +
              '</div>' +
              '<div class="field">' +
                '<label for="login-pass">密码</label>' +
                '<input class="input" id="login-pass" name="password" type="password" placeholder="输入密码" autocomplete="current-password" required>' +
              '</div>' +
              '<button class="btn primary fill" type="submit" id="login-submit" style="height:40px;margin-top:6px">登录</button>' +
            '</form>' +
            '<div class="login-foot"><span>Mygram Console</span><span>自托管 · 内网可用</span></div>' +
          '</div>' +
        '</section>' +
      '</div>';
  }

  function renderDenied() {
    const u = S.user || {};
    app.innerHTML =
      '<div class="boot" style="background:var(--paper)">' +
        '<div class="card" style="width:min(92vw,460px);padding:32px;text-align:center">' +
          '<div style="width:46px;height:46px;margin:0 auto 14px;border-radius:50%;display:grid;place-items:center;background:var(--clay-soft);color:var(--clay)">' + icon('lock', 22) + '</div>' +
          '<h2 style="font-size:22px">暂无管理权限</h2>' +
          '<p class="muted" style="margin:10px 0 18px;line-height:1.7">当前登录账号 <b>' + esc(u.displayName || u.username || '') + '</b>（@' + esc(u.username || '') + '）不是管理员。<br>请由超级管理员在后台或数据库中授予管理员身份。</p>' +
          '<button class="btn" data-act="logout">切换账号</button>' +
        '</div>' +
      '</div>';
  }

  /* ---------- Shell ---------- */
  const NAV = [
    { group: '工作台', items: [ { id: 'overview', label: '概览', icon: 'grid' } ] },
    { group: '内容', items: [
      { id: 'users', label: '用户', icon: 'users' },
      { id: 'chats', label: '聊天记录', icon: 'chat' },
      { id: 'media', label: '媒体库', icon: 'image' }
    ] },
    { group: '运营', items: [
      { id: 'versions', label: '版本发布', icon: 'rocket' },
      { id: 'logs', label: '审计日志', icon: 'scroll' }
    ] },
    { group: '系统', items: [ { id: 'settings', label: '设置', icon: 'settings' } ] }
  ];

  function pageMeta() {
    switch (S.view) {
      case 'overview': return { eyebrow: '工作台 / WORKBENCH', title: '概览', sub: '服务状态、内容规模与最近动态' };
      case 'users': return { eyebrow: '内容 / MEMBERS', title: '用户', sub: '管理账号、角色权限与登录状态' };
      case 'chats':
        if (S.chatId) return { eyebrow: '内容 / 聊天记录 / 详情', title: S.chatDetail ? S.chatDetail.chat.title : '聊天详情', sub: '查看完整消息记录、编辑资料与成员管理' };
        return { eyebrow: '内容 / CONVERSATIONS', title: '聊天记录', sub: '所有私聊、群组与频道的消息与资料' };
      case 'media': return { eyebrow: '内容 / MEDIA LIBRARY', title: '媒体库', sub: '浏览、预览与清理用户上传的图片、视频与文件' };
      case 'logs': return { eyebrow: '运营 / AUDIT TRAIL', title: '审计日志', sub: '管理员操作记录与关键事件追踪' };
      case 'versions': return { eyebrow: '运营 / RELEASES', title: '版本发布', sub: '上传新的 APK，发布与管理客户端自动更新' };
      case 'settings': return { eyebrow: '系统 / SETTINGS', title: '设置', sub: '审计可见性、删除策略与证书配置' };
      default: return { eyebrow: 'WORKBENCH', title: '概览', sub: '' };
    }
  }

  function renderShell() {
    if (!S.token) { renderLogin(); return; }
    if (!S.user) {
      app.innerHTML = '<div class="boot">正在验证身份…</div>';
      return;
    }
    const isSuper = !!(S.user.isAdmin && S.user.isSuperAdmin) || !!(S.user.isSuperAdmin);
    if (!S.user.isAdmin && !S.user.isSuperAdmin) { renderDenied(); return; }
    const meta = pageMeta();
    let navHtml = '';
    NAV.forEach(function (g) {
      navHtml += '<div class="side-group"><div class="side-label">' + esc(g.group) + '</div>';
      g.items.forEach(function (it) {
        const active = S.view === it.id || (S.view === 'chats' && it.id === 'chats');
        navHtml += '<a class="nav-item' + (active ? ' active' : '') + '" href="#' + it.id + '" data-act="nav">' + icon(it.icon, 17) + '<span>' + esc(it.label) + '</span></a>';
      });
      navHtml += '</div>';
    });
    const user = S.user;
    app.innerHTML =
      (S.sidebarOpen ? '<div class="sidebar-backdrop" data-act="close-sidebar"></div>' : '') +
      '<div class="mobile-bar">' +
        '<button class="icon-btn" data-act="toggle-sidebar" aria-label="菜单">' + icon('menu', 19) + '</button>' +
        '<div class="brand-mini">Mygram 控制台</div>' +
        '<button class="icon-btn" data-act="refresh" aria-label="刷新">' + icon('refresh', 17) + '</button>' +
      '</div>' +
      '<div class="shell">' +
        '<aside class="sidebar' + (S.sidebarOpen ? ' open' : '') + '">' +
          '<div class="side-brand"><span class="brand-glyph">M</span><div class="word">Mygram<small>CONSOLE</small></div></div>' +
          navHtml +
          '<div class="side-spacer"></div>' +
          '<div class="side-user">' +
            avatar(user.displayName || user.username, user.id, 'sm') +
            '<div class="meta"><div class="name">' + esc(user.displayName || user.username) + '</div><div class="handle">@' + esc(user.username) + (isSuper ? ' · 超级管理员' : ' · 管理员') + '</div></div>' +
            '<button class="icon-btn" data-act="logout" title="退出登录" aria-label="退出登录">' + icon('logout', 16) + '</button>' +
          '</div>' +
        '</aside>' +
        '<main class="main">' +
          '<header class="topbar">' +
            '<div>' +
              '<div class="eyebrow">' + esc(meta.eyebrow) + '</div>' +
              '<h1>' + esc(meta.title) + '</h1>' +
              '<div class="page-sub">' + esc(meta.sub) + '</div>' +
            '</div>' +
            '<div class="top-actions">' +
              (S.serverTls ? '<span class="pill green" title="HTTPS / WSS 已启用"><span class="dot-live"></span>TLS 已启用</span>' : '') +
              '<button class="btn sm" data-act="refresh">' + icon('refresh', 14) + '刷新</button>' +
            '</div>' +
          '</header>' +
          '<div id="view-root">' + viewContent() + '</div>' +
        '</main>' +
      '</div>';
  }

  function viewContent() {
    let html = '';
    if (S.loading) html += '<div class="loading-line"></div>';
    if (S.error) {
      html += '<div class="error-box"><div class="t">加载失败</div><div>' + esc(S.error) + '</div><button class="btn sm" style="margin-top:12px" data-act="retry">重试</button></div>';
      return html;
    }
    switch (S.view) {
      case 'overview': html += renderOverview(); break;
      case 'users': html += renderUsers(); break;
      case 'chats': html += S.chatId ? renderChatDetail() : renderChats(); break;
      case 'media': html += renderMedia(); break;
      case 'logs': html += renderLogs(); break;
      case 'versions': html += renderVersions(); break;
      case 'settings': html += renderSettings(); break;
      default: html += renderOverview();
    }
    return html;
  }

  /* ---------- Overview ---------- */
  function renderOverview() {
    const o = S.overview;
    if (!o) return S.loading ? '<div class="boot-box">正在读取概览数据…</div>' : '';
    const daily = o.dailyMessages || [];
    const maxDaily = Math.max.apply(null, [1].concat(daily.map(function (d) { return d.count || 0; })));
    let bars = '';
    daily.forEach(function (d, i) {
      const h = Math.max(2, Math.round(((d.count || 0) / maxDaily) * 100));
      const label = d.count ? String(d.count) : '';
      const dayTxt = String(d.day || '').slice(5);
      bars += '<div class="bar-col" title="' + escAttr(d.day) + '：' + (d.count || 0) + ' 条消息">' +
        '<div class="bar-val">' + esc(label) + '</div>' +
        '<div class="bar-track"><div class="bar-fill" style="height:' + h + '%"></div></div>' +
        '<div class="bar-day">' + esc(i % 2 === 0 ? dayTxt : '') + '</div>' +
      '</div>';
    });
    const k = o.kindCounts || { dm: o.directMessages || 0, group: o.groups || 0, channel: o.channels || 0 };
    const totalKinds = Math.max(1, (k.dm || 0) + (k.group || 0) + (k.channel || 0));
    const R = 38, C = 2 * Math.PI * R;
    const segs = [
      { key: 'dm', label: '私聊', value: k.dm || 0, color: '#536579' },
      { key: 'group', label: '群组', value: k.group || 0, color: '#a85432' },
      { key: 'channel', label: '频道', value: k.channel || 0, color: '#2f5b4e' }
    ];
    let offset = 0, donut = '';
    segs.forEach(function (s) {
      const frac = s.value / totalKinds;
      const len = frac * C;
      if (s.value > 0) {
        donut += '<circle cx="52" cy="52" r="' + R + '" fill="none" stroke="' + s.color + '" stroke-width="15" stroke-dasharray="' + len.toFixed(2) + ' ' + (C - len).toFixed(2) + '" stroke-dashoffset="' + (-offset).toFixed(2) + '" transform="rotate(-90 52 52)"/>';
      }
      offset += len;
    });
    const legend = segs.map(function (s) {
      return '<div class="item"><span class="dot" style="background:' + s.color + '"></span><span>' + s.label + '</span><span class="num">' + s.value + '</span></div>';
    }).join('');

    const topChats = (o.topChats || []).map(function (c) {
      return '<a class="list-row" href="#chats/' + c.id + '" style="color:inherit">' +
        kindPill(c.kind) +
        '<div class="grow"><div class="title">' + esc(c.title) + '</div><div class="sub">#' + c.id + ' · ' + kindLabel(c.kind) + '</div></div>' +
        '<div class="count">' + c.messageCount + '<span style="font-family:var(--sans);font-size:10px;color:var(--muted);font-weight:400"> 条</span></div>' +
      '</a>';
    }).join('') || '<div class="empty"><div class="t">还没有聊天</div><div class="s">用户创建对话后会出现在这里</div></div>';

    const logs = (o.recentLogs || []).map(function (l) {
      return '<div class="list-row">' +
        '<span class="pill slate">' + esc(String(l.action || '').split('.').slice(-1)[0]) + '</span>' +
        '<div class="grow"><div class="title">' + esc(l.actorUsername || ('用户 #' + (l.actorId || '系统'))) + ' · ' + esc(l.action) + '</div><div class="sub">' + esc(l.detail || '') + '</div></div>' +
        '<div class="muted" style="font-size:11.5px;white-space:nowrap">' + esc(timeAgo(l.createdAt)) + '</div>' +
      '</div>';
    }).join('') || '<div class="empty"><div class="t">暂无操作记录</div></div>';

    const server = o.server || {};
    const tlsBadge = server.tls
      ? '<span class="pill green"><span class="dot-live"></span>已启用</span>'
      : '<span class="pill amber">未启用</span>';

    return '' +
      '<div class="section-stack">' +
        '<div class="grid cols-4">' +
          '<div class="card stat-card">' +
            '<div class="stat-label"><span>注册用户</span>' + icon('users', 15) + '</div>' +
            '<div class="stat-value">' + (o.users || 0) + '</div>' +
            '<div class="stat-sub"><span>管理员 <b>' + (o.admins || 0) + '</b></span><span>已封禁 <b>' + (o.bannedUsers || 0) + '</b></span><span>近 5 分钟在线 <b>' + (o.onlineNow || 0) + '</b></span></div>' +
          '</div>' +
          '<div class="card stat-card clay">' +
            '<div class="stat-label"><span>聊天与频道</span>' + icon('chat', 15) + '</div>' +
            '<div class="stat-value">' + (o.chats || 0) + '</div>' +
            '<div class="stat-sub"><span>私聊 <b>' + (o.directMessages || 0) + '</b></span><span>群组 <b>' + (o.groups || 0) + '</b></span><span>频道 <b>' + (o.channels || 0) + '</b></span></div>' +
          '</div>' +
          '<div class="card stat-card amber">' +
            '<div class="stat-label"><span>消息总数</span>' + icon('scroll', 15) + '</div>' +
            '<div class="stat-value">' + (o.messages || 0) + '</div>' +
            '<div class="stat-sub"><span>已删除 <b>' + (o.deletedMessages || 0) + '</b></span><span>保留率 <b>' + (o.messages ? Math.round((1 - (o.deletedMessages || 0) / o.messages) * 100) : 100) + '%</b></span></div>' +
          '</div>' +
          '<div class="card stat-card slate">' +
            '<div class="stat-label"><span>媒体文件</span>' + icon('image', 15) + '</div>' +
            '<div class="stat-value">' + (o.media || 0) + '</div>' +
            '<div class="stat-sub"><span>占用空间 <b>' + fmtBytes(o.mediaBytes) + '</b></span><span>已发布版本 <b>' + (o.publishedVersions || 0) + '</b></span></div>' +
          '</div>' +
        '</div>' +

        '<div class="grid main-side">' +
          '<div class="card">' +
            '<div class="card-head"><h3>近 14 天消息量</h3><div class="aside">按本地日期统计</div></div>' +
            '<div class="chart-wrap"><div class="bar-chart">' + (bars || '<div class="empty"><div class="t">暂无消息数据</div></div>') + '</div></div>' +
          '</div>' +
          '<div class="card">' +
            '<div class="card-head"><h3>聊天类型分布</h3><div class="aside">共 ' + (o.chats || 0) + ' 个会话</div></div>' +
            '<div class="donut-box">' +
              '<svg width="104" height="104" viewBox="0 0 104 104" style="flex:0 0 auto">' +
                '<circle cx="52" cy="52" r="' + R + '" fill="none" stroke="#e8e1d2" stroke-width="15"/>' +
                donut +
                '<text x="52" y="49" text-anchor="middle" font-family="Georgia,serif" font-size="21" font-weight="600" fill="#1f2621">' + (o.chats || 0) + '</text>' +
                '<text x="52" y="65" text-anchor="middle" font-family="-apple-system,sans-serif" font-size="9" fill="#7b7d70" letter-spacing="1">TOTAL</text>' +
              '</svg>' +
              '<div class="donut-legend">' + legend + '</div>' +
            '</div>' +
          '</div>' +
        '</div>' +

        '<div class="grid main-side">' +
          '<div class="card">' +
            '<div class="card-head"><h3>活跃聊天</h3><a href="#chats" class="aside" style="color:var(--forest-2);text-decoration:none">查看全部</a></div>' +
            '<div class="list-plain">' + topChats + '</div>' +
          '</div>' +
          '<div class="section-stack">' +
            '<div class="card">' +
              '<div class="card-head"><h3>服务状态</h3>' + tlsBadge + '</div>' +
              '<dl class="kv-grid">' +
                '<dt>服务版本</dt><dd>' + esc(server.version || '—') + '</dd>' +
                '<dt>传输加密</dt><dd>' + (server.tls ? 'HTTPS / WSS' : 'HTTP（未加密）') + '</dd>' +
                '<dt>数据连接</dt><dd>' + esc(server.dbPath || '—') + '</dd>' +
                '<dt>上传目录</dt><dd>' + esc(server.uploadDir || '—') + '</dd>' +
                '<dt>服务器时间</dt><dd>' + esc(fmtDate(o.time)) + '</dd>' +
              '</dl>' +
            '</div>' +
            '<div class="card">' +
              '<div class="card-head"><h3>最近操作</h3><a href="#logs" class="aside" style="color:var(--forest-2);text-decoration:none">全部日志</a></div>' +
              '<div class="list-plain">' + logs + '</div>' +
            '</div>' +
          '</div>' +
        '</div>' +
      '</div>';
  }

  /* ---------- Users ---------- */
  function renderUsers() {
    const isSuper = !!S.user.isSuperAdmin;
    const rows = S.users.map(function (u) {
      const roles = [];
      if (u.isSuperAdmin) roles.push('<span class="pill clay">超级管理员</span>');
      else if (u.isAdmin) roles.push('<span class="pill slate">管理员</span>');
      else roles.push('<span class="pill gray">普通用户</span>');
      if (u.isBanned) roles.push('<span class="pill red">已封禁</span>');
      return '<tr>' +
        '<td><div class="user-cell">' + avatar(u.displayName || u.username, u.id) + '<div><div class="name">' + esc(u.displayName || u.username) + '</div><div class="handle">@' + esc(u.username) + ' · ID ' + u.id + '</div></div></div></td>' +
        '<td>' + roles.join(' ') + '</td>' +
        '<td class="num">' + (u.chatCount || 0) + '</td>' +
        '<td class="num">' + (u.messageCount || 0) + '</td>' +
        '<td class="num">' + (u.mediaCount || 0) + '</td>' +
        '<td><div>' + esc(u.lastLoginAt ? timeAgo(u.lastLoginAt) : '从未登录') + '</div><div class="cell-sub">注册 ' + esc(fmtDate(u.createdAt)) + '</div></td>' +
        '<td class="actions"><button class="btn sm" data-act="edit-user" data-id="' + u.id + '"' + (isSuper ? '' : ' disabled title="仅超级管理员可修改"') + '>' + icon('edit', 13) + '编辑</button></td>' +
      '</tr>';
    }).join('');
    return '' +
      '<div class="toolbar">' +
        '<form class="toolbar-left" data-form="users-search">' +
          '<div class="search-box">' + icon('search', 15) + '<input class="input" name="q" value="' + escAttr(S.usersQ) + '" placeholder="搜索用户名、昵称或 ID，回车确认"></div>' +
          '<button class="btn sm" type="submit">搜索</button>' +
          (S.usersQ ? '<a class="btn ghost sm" href="#users" data-act="clear-users-search">清除</a>' : '') +
        '</form>' +
        '<div class="toolbar-right"><span class="result-count">共 ' + S.users.length + ' 位用户</span>' + (isSuper ? '' : '<span class="pill amber">只读</span>') + '</div>' +
      '</div>' +
      '<div class="card"><div class="table-wrap">' +
        (S.users.length
          ? '<table class="data"><thead><tr><th>用户</th><th>角色 / 状态</th><th>会话</th><th>消息</th><th>媒体</th><th>最近登录</th><th></th></tr></thead><tbody>' + rows + '</tbody></table>'
          : '<div class="empty"><div class="glyph">无</div><div class="t">没有找到匹配的用户</div><div class="s">换个关键词试试</div></div>') +
      '</div></div>';
  }

  function openUserModal(id) {
    const u = S.users.find(function (x) { return x.id === Number(id); });
    if (!u) return;
    const self = u.id === S.user.id;
    openModal(
      '<form data-form="user-edit" data-id="' + u.id + '">' +
        '<div class="modal-head"><div><h3>编辑用户</h3><div class="sub">@' + esc(u.username) + ' · ID ' + u.id + '</div></div><button type="button" class="icon-btn" data-act="modal-close">' + icon('x', 18) + '</button></div>' +
        '<div class="modal-body">' +
          '<div class="field"><label for="ue-name">显示名称</label><input class="input" id="ue-name" name="displayName" value="' + escAttr(u.displayName || '') + '" maxlength="64" required></div>' +
          '<div class="switch-row"><div><div class="title">管理员</div><div class="desc">可登录管理后台查看聊天记录与媒体库。</div></div><label class="switch"><input id="ue-admin" name="isAdmin" type="checkbox"' + (u.isAdmin ? ' checked' : '') + '><span></span></label></div>' +
          '<div class="switch-row"><div><div class="title">超级管理员</div><div class="desc">可修改配置、封禁用户、删除聊天与发布版本。自动包含管理员权限。</div></div><label class="switch"><input id="ue-super" name="isSuperAdmin" type="checkbox"' + (u.isSuperAdmin ? ' checked' : '') + '><span></span></label></div>' +
          '<div class="switch-row"><div><div class="title">封禁账号</div><div class="desc">' + (self ? '不能封禁当前登录账号。' : '封禁后该用户无法登录客户端，现有令牌立即失效。') + '</div></div><label class="switch"><input id="ue-ban" name="isBanned" type="checkbox"' + (u.isBanned ? ' checked' : '') + (self ? ' disabled' : '') + '><span></span></label></div>' +
          '<div class="field" style="margin-top:14px"><label for="ue-pass">重置密码</label><input class="input" id="ue-pass" name="password" type="password" placeholder="留空则不修改（至少 6 位）" autocomplete="new-password"><div class="hint">仅在需要帮用户重置密码时填写。</div></div>' +
        '</div>' +
        '<div class="modal-foot"><button type="button" class="btn" data-act="modal-close">取消</button><button type="submit" class="btn primary">保存修改</button></div>' +
      '</form>'
    );
  }

  /* ---------- Chats list ---------- */
  function renderChats() {
    const tabs = [['', '全部'], ['dm', '私聊'], ['group', '群组'], ['channel', '频道']].map(function (t) {
      return '<button class="tab' + (S.chatKind === t[0] ? ' active' : '') + '" data-act="chat-kind" data-kind="' + t[0] + '">' + t[1] + '</button>';
    }).join('');
    const rows = S.chats.map(function (c) {
      const title = c.title || ('会话 #' + c.id);
      const sub = c.kind === 'channel' && c.username ? '@' + c.username : (c.kind === 'dm' && c.peer && c.peer.username ? '@' + c.peer.username : '会话 #' + c.id);
      return '<tr>' +
        '<td><div class="user-cell">' + avatar(title, c.id, c.kind === 'dm' ? '' : 'square') + '<div><div class="name">' + esc(title) + '</div><div class="handle">' + esc(sub) + '</div></div></div></td>' +
        '<td>' + kindPill(c.kind) + '</td>' +
        '<td class="num">' + (c.memberCount || 0) + '</td>' +
        '<td class="num">' + (c.messageCount || 0) + '</td>' +
        '<td class="num">' + (c.deletedCount ? '<span style="color:var(--clay);font-weight:600">' + c.deletedCount + '</span>' : '0') + '</td>' +
        '<td class="num">' + (c.mediaCount || 0) + '</td>' +
        '<td><div>' + esc(timeAgo(c.updatedAt)) + '</div><div class="cell-sub">' + esc(fmtDate(c.updatedAt)) + '</div></td>' +
        '<td class="actions"><a class="btn sm" href="#chats/' + c.id + '">' + icon('eye', 13) + '查看记录</a></td>' +
      '</tr>';
    }).join('');
    const limit = 40;
    return '' +
      '<div class="toolbar">' +
        '<div class="toolbar-left">' +
          '<div class="tabs">' + tabs + '</div>' +
          '<form data-form="chats-search" class="row"><div class="search-box">' + icon('search', 15) + '<input class="input" name="q" value="' + escAttr(S.chatQ) + '" placeholder="搜索标题、用户名或成员，回车确认"></div><button class="btn sm" type="submit">搜索</button>' + (S.chatQ ? '<button class="btn ghost sm" type="button" data-act="clear-chats-search">清除</button>' : '') + '</form>' +
        '</div>' +
        '<div class="toolbar-right"><span class="result-count">共 ' + S.chatTotal + ' 个会话</span></div>' +
      '</div>' +
      '<div class="card">' +
        '<div class="table-wrap">' +
          (S.chats.length
            ? '<table class="data"><thead><tr><th>聊天</th><th>类型</th><th>成员</th><th>消息</th><th>已删除</th><th>媒体</th><th>最近更新</th><th></th></tr></thead><tbody>' + rows + '</tbody></table>'
            : '<div class="empty"><div class="glyph">空</div><div class="t">没有符合条件的聊天</div><div class="s">调整筛选或搜索关键词</div></div>') +
        '</div>' +
        (S.chatTotal > limit ? pager(S.chatTotal, S.chatOffset, limit, 'page-chats') : '') +
      '</div>';
  }

  function pager(total, offset, limit, act) {
    const from = total ? offset + 1 : 0;
    const to = Math.min(total, offset + limit);
    return '<div class="pagination">' +
      '<span>第 ' + from + '–' + to + ' 条，共 ' + total + ' 条</span>' +
      '<div class="row">' +
        '<button class="btn xs" data-act="' + act + '" data-offset="' + Math.max(0, offset - limit) + '"' + (offset <= 0 ? ' disabled' : '') + '>上一页</button>' +
        '<button class="btn xs" data-act="' + act + '" data-offset="' + (offset + limit) + '"' + (to >= total ? ' disabled' : '') + '>下一页</button>' +
      '</div>' +
    '</div>';
  }

  /* ---------- Chat detail ---------- */
  function renderMsgMedia(m) {
    if (!m) return '';
    const ic = mediaIconName(m.mime);
    const isImg = !m.encrypted && m.mime && m.mime.indexOf('image/') === 0;
    const dur = fmtDuration(m.duration);
    if (m.encrypted) {
      return '<div class="msg-media" style="cursor:default">' +
        '<span class="media-icon">' + icon('lock', 20) + '</span>' +
        '<span style="min-width:0"><span class="name" style="display:block">' + esc(m.filename || ('媒体 #' + m.id)) + '</span><span class="meta">端到端加密媒体 · 服务端不可预览 · ' + esc(m.mime || '文件') + ' · ' + fmtBytes(m.size) + (dur ? ' · ' + dur : '') + '</span></span>' +
      '</div>';
    }
    return '<a class="msg-media" href="' + escAttr(m.url) + '" target="_blank" rel="noopener" data-act="preview-media-url" data-id="' + m.id + '">' +
      (isImg ? '<img src="' + escAttr(m.url) + '" alt="" loading="lazy">' : '<span class="media-icon">' + icon(ic, 20) + '</span>') +
      '<span style="min-width:0"><span class="name" style="display:block">' + esc(m.filename || ('媒体 #' + m.id)) + '</span><span class="meta">' + esc(m.mime || '文件') + ' · ' + fmtBytes(m.size) + (dur ? ' · ' + dur : '') + '</span></span>' +
    '</a>';
  }

  function renderMessage(m) {
    const deleted = !!m.isDeleted;
    const senderName = (m.sender && (m.sender.displayName || m.sender.username)) || ('用户 #' + m.senderId);
    const hasText = m.text != null && String(m.text) !== '';
    const keep = deleted && hasText;
    let versionsHtml = '';
    if (m.versions && m.versions.length) {
      versionsHtml = '<details class="raw" style="margin-top:8px"><summary>编辑历史 · ' + m.versions.length + ' 个历史版本</summary><div class="raw-body">' +
        (m.originalText ? '<div class="msg-version"><b>原始文本：</b>' + esc(protectedText(m.originalText)) + '</div>' : '') +
        m.versions.map(function (v) {
          return '<div class="msg-version"><b>v' + v.version + '</b> · ' + esc(fmtDate(v.createdAt)) + ' · 编辑者 #' + (v.editorId || '—') + '<div style="color:var(--ink-2);white-space:pre-wrap;margin-top:2px">' + esc(protectedText(v.text)) + '</div></div>';
        }).join('') +
      '</div></details>';
    }
    const actions = [];
    if (deleted) {
      actions.push('<span class="pill clay">已删除</span>');
      if (m.deletedBy) actions.push('<span class="pill gray">操作者 #' + m.deletedBy + '</span>');
      if (S.user.isSuperAdmin) {
        if (hasText || m.media) actions.push('<button class="btn xs" data-act="msg-restore" data-id="' + m.id + '">' + icon('restore', 12) + '恢复消息</button>');
        actions.push('<button class="btn xs soft-danger" data-act="msg-purge" data-id="' + m.id + '">彻底清除</button>');
      }
    } else {
      actions.push('<button class="btn xs soft-danger" data-act="msg-delete" data-id="' + m.id + '">' + icon('trash', 12) + '删除消息</button>');
      if (S.user.isSuperAdmin) actions.push('<button class="btn xs soft-danger" data-act="msg-purge" data-id="' + m.id + '">彻底清除</button>');
    }
    const metaBits = [];
    if (m.type) metaBits.push('<span class="pill gray">' + esc(m.type) + '</span>');
    if (m.replyToId) metaBits.push('<span>回复 #' + m.replyToId + '</span>');
    if (m.groupedId) metaBits.push('<span>相册 ' + esc(String(m.groupedId).slice(-6)) + '</span>');
    if (m.ttlSeconds) metaBits.push('<span>阅后即焚 ' + esc(fmtDuration(m.ttlSeconds)) + '</span>');
    if (m.editedAt) metaBits.push('<span>编辑于 ' + esc(fmtDate(m.editedAt)) + '</span>');
    return '<div class="msg-row' + (deleted ? ' deleted' : '') + '">' +
      avatar(senderName, m.senderId, 'sm') +
      '<div class="msg-main">' +
        '<div class="msg-head"><span class="sender">' + esc(senderName) + '</span><span class="muted" style="font-size:11px">@' + esc(m.sender ? m.sender.username : '') + '</span><span class="time">' + esc(fmtFullDate(m.createdAt)) + '</span><span class="msg-id">#' + m.id + '</span></div>' +
        (hasText ? '<div class="msg-text' + (keep ? ' keep' : '') + '">' + esc(protectedText(m.text)) + '</div>' : (deleted ? '<div class="msg-text" style="color:var(--muted);font-style:italic">（原内容已清除）</div>' : '')) +
        (m.media ? renderMsgMedia(m.media) : '') +
        (keep ? '<div class="msg-original" style="border-left-color:var(--clay)">已删除，管理员仍可查看保留的原始内容</div>' : '') +
        (m.deletedAt ? '<div class="msg-meta-line"><span>删除时间 ' + esc(fmtFullDate(m.deletedAt)) + '</span></div>' : '') +
        versionsHtml +
        '<div class="msg-meta-line">' + metaBits.join('') + '</div>' +
        '<div class="msg-actions">' + actions.join('') + '</div>' +
      '</div>' +
    '</div>';
  }

  function renderChatDetail() {
    if (!S.chatDetail) return S.loading ? '<div class="boot-box">正在读取聊天详情…</div>' : '';
    const chat = S.chatDetail.chat;
    const title = chat.title || ('会话 #' + chat.id);
    const members = chat.members || [];
    const msgs = S.chatMessages.map(renderMessage).join('');
    const memberRows = members.map(function (mm) {
      const u = mm.user || {};
      const roleActions = [];
      if (mm.role !== 'owner' && S.user.isSuperAdmin) {
        roleActions.push('<button class="btn xs" data-act="member-role" data-uid="' + u.id + '" data-role="' + (mm.role === 'admin' ? 'member' : 'admin') + '">' + (mm.role === 'admin' ? '设为成员' : '设为管理员') + '</button>');
        roleActions.push('<button class="btn xs soft-danger" data-act="member-remove" data-uid="' + u.id + '">移除</button>');
      }
      return '<div class="member-row">' + avatar(u.displayName || u.username, u.id, 'sm') +
        '<div class="meta"><div class="name">' + esc(u.displayName || u.username) + (u.isBanned ? ' <span class="pill red" style="font-size:10px">封禁</span>' : '') + '</div><div class="handle">@' + esc(u.username || '') + ' · 加入 ' + esc(fmtDate(mm.joinedAt)) + '</div></div>' +
        '<div class="row" style="gap:5px;flex-wrap:wrap;justify-content:flex-end">' + rolePill(mm.role) + roleActions.join('') + '</div>' +
      '</div>';
    }).join('') || '<div class="empty"><div class="t">暂无成员</div></div>';

    const headerActions = [];
    if (chat.kind !== 'dm' && S.user.isSuperAdmin) headerActions.push('<button class="btn sm" data-act="edit-chat">' + icon('edit', 13) + '编辑资料</button>');
    if (chat.kind !== 'dm' && S.user.isSuperAdmin) headerActions.push('<button class="btn sm" data-act="add-member">' + icon('plus', 13) + '添加成员</button>');
    if (S.user.isSuperAdmin) headerActions.push('<button class="btn sm soft-danger" data-act="delete-chat">' + icon('trash', 13) + '删除聊天</button>');

    return '' +
      '<div class="back-row"><a class="btn ghost sm" href="#chats" data-act="nav">' + icon('back', 14) + '返回聊天记录</a></div>' +
      '<div class="card chat-hero" style="margin-bottom:18px">' +
        avatar(title, chat.id, 'lg' + (chat.kind === 'dm' ? '' : ' square')) +
        '<div class="info">' +
          '<div class="row wrap" style="gap:8px"><h2>' + esc(title) + '</h2>' + kindPill(chat.kind) + (chat.rawTitle && chat.kind === 'dm' ? '' : '') + '</div>' +
          '<div class="sub">' +
            '<span>会话 #' + chat.id + '</span>' +
            (chat.username ? '<span>@' + esc(chat.username) + '</span>' : '') +
            '<span>创建于 ' + esc(fmtDate(chat.createdAt)) + '</span>' +
            '<span>更新于 ' + esc(timeAgo(chat.updatedAt)) + '</span>' +
            (chat.ttlPeriod ? '<span class="pill amber">TTL ' + chat.ttlPeriod + 's</span>' : '') +
          '</div>' +
          (chat.about ? '<p style="margin-top:10px;color:var(--ink-2);font-size:13px">' + esc(chat.about) + '</p>' : '') +
          '<div class="stats">' +
            '<div class="stat"><b>' + (chat.messageCount || 0) + '</b><span>消息总数</span></div>' +
            '<div class="stat"><b>' + (chat.deletedCount || 0) + '</b><span>已删除</span></div>' +
            '<div class="stat"><b>' + members.length + '</b><span>成员</span></div>' +
            '<div class="stat"><b>' + (chat.mediaCount || 0) + '</b><span>含媒体消息</span></div>' +
          '</div>' +
        '</div>' +
        '<div class="hero-actions">' + headerActions.join('') + '</div>' +
      '</div>' +
      '<div class="chat-cols">' +
        '<div class="card">' +
          '<div class="card-head">' +
            '<div><h3>消息记录</h3><div class="aside" style="margin-top:3px">共 ' + (S.chatDetail.total || chat.messageCount || 0) + ' 条' + (S.chatMsgQ ? ' · 搜索 “' + esc(S.chatMsgQ) + '”' : '') + '</div></div>' +
            '<form data-form="msg-search" class="row" style="gap:6px"><div class="search-box">' + icon('search', 14) + '<input class="input" name="q" value="' + escAttr(S.chatMsgQ) + '" placeholder="搜索消息内容 / ID" style="width:190px;height:32px"></div><button class="btn xs" type="submit">搜索</button>' + (S.chatMsgQ ? '<button class="btn ghost xs" type="button" data-act="clear-msg-search">清除</button>' : '') + '</form>' +
          '</div>' +
          (S.chatHasMore ? '<div style="padding:10px 20px;border-bottom:1px solid var(--line);text-align:center"><button class="btn xs" data-act="msg-older">' + icon('clock', 12) + '加载更早的消息</button></div>' : '') +
          '<div class="msg-list">' + (msgs || '<div class="empty"><div class="glyph">信</div><div class="t">没有消息记录</div><div class="s">' + (S.chatMsgQ ? '没有匹配当前关键词的消息' : '这个会话里还没有消息') + '</div></div>') + '</div>' +
        '</div>' +
        '<div class="section-stack">' +
          '<div class="card">' +
            '<div class="card-head"><h3>成员</h3><span class="aside">' + members.length + ' 人</span></div>' +
            '<div>' + memberRows + '</div>' +
            (chat.kind !== 'dm' && S.user.isSuperAdmin ? '<div class="side-card-section" style="border-top:1px solid var(--line);border-bottom:0"><button class="btn sm fill" data-act="add-member">' + icon('plus', 14) + '添加成员</button></div>' : '') +
          '</div>' +
          '<div class="card">' +
            '<div class="card-head"><h3>会话信息</h3></div>' +
            '<dl class="kv-grid">' +
              '<dt>类型</dt><dd>' + esc(kindLabel(chat.kind)) + '</dd>' +
              '<dt>会话 ID</dt><dd>' + chat.id + '</dd>' +
              '<dt>所有者</dt><dd>' + (chat.owner ? '@' + esc(chat.owner.username) + '（' + esc(chat.owner.displayName || '') + '）' : '—') + '</dd>' +
              '<dt>频道用户名</dt><dd>' + (chat.username ? '@' + esc(chat.username) : '—') + '</dd>' +
              '<dt>TTL 周期</dt><dd>' + (chat.ttlPeriod ? chat.ttlPeriod + ' 秒' : '关闭') + '</dd>' +
              '<dt>创建时间</dt><dd>' + esc(fmtDate(chat.createdAt)) + '</dd>' +
            '</dl>' +
          '</div>' +
        '</div>' +
      '</div>';
  }

  function openChatEditModal() {
    if (!S.chatDetail) return;
    const c = S.chatDetail.chat;
    openModal(
      '<form data-form="chat-edit" data-id="' + c.id + '">' +
        '<div class="modal-head"><div><h3>编辑聊天资料</h3><div class="sub">' + esc(kindLabel(c.kind)) + ' · #' + c.id + '</div></div><button type="button" class="icon-btn" data-act="modal-close">' + icon('x', 18) + '</button></div>' +
        '<div class="modal-body">' +
          '<div class="field"><label for="ce-title">标题</label><input class="input" id="ce-title" name="title" value="' + escAttr(c.rawTitle || c.title || '') + '" maxlength="128" required></div>' +
          (c.kind === 'channel' ? '<div class="field"><label for="ce-username">频道用户名</label><input class="input" id="ce-username" name="username" value="' + escAttr(c.username || '') + '" placeholder="3-32 位小写字母、数字或下划线，留空则不设置"><div class="hint">公开频道可通过 @username 搜索加入。</div></div>' : '') +
          '<div class="field"><label for="ce-about">简介</label><textarea class="textarea" id="ce-about" name="about" maxlength="255" placeholder="可选，最多 255 字">' + esc(c.about || '') + '</textarea></div>' +
          '<div class="field"><label for="ce-ttl">TTL 自动销毁（秒）</label><input class="input" id="ce-ttl" name="ttlPeriod" type="number" min="0" value="' + (c.ttlPeriod || 0) + '"><div class="hint">0 表示关闭；新消息发出后按此周期自动过期。</div></div>' +
        '</div>' +
        '<div class="modal-foot"><button type="button" class="btn" data-act="modal-close">取消</button><button type="submit" class="btn primary">保存</button></div>' +
      '</form>', 'wide'
    );
  }

  async function openAddMemberModal() {
    const chat = S.chatDetail && S.chatDetail.chat;
    if (!chat) return;
    let users = [];
    try {
      const r = await api('/admin/users');
      users = r.users || [];
    } catch (e) { toast(e.message, 'error'); return; }
    const existing = {};
    (chat.members || []).forEach(function (m) { if (m.user) existing[m.user.id] = true; });
    const candidates = users.filter(function (u) { return !existing[u.id]; });
    if (!candidates.length) {
      openModal('<div class="modal-head"><div><h3>添加成员</h3><div class="sub">所有用户都已经在该会话中</div></div><button class="icon-btn" data-act="modal-close">' + icon('x', 18) + '</button></div><div class="modal-foot"><button class="btn" data-act="modal-close">关闭</button></div>');
      return;
    }
    const opts = candidates.map(function (u) {
      return '<option value="' + u.id + '">' + esc((u.displayName || u.username) + ' (@' + u.username + ' · ID ' + u.id + ')') + (u.isBanned ? ' [已封禁]' : '') + '</option>';
    }).join('');
    openModal(
      '<form data-form="member-add" data-id="' + chat.id + '">' +
        '<div class="modal-head"><div><h3>添加成员</h3><div class="sub">加入「' + esc(chat.title) + '」</div></div><button type="button" class="icon-btn" data-act="modal-close">' + icon('x', 18) + '</button></div>' +
        '<div class="modal-body"><div class="field"><label for="am-user">选择用户</label><select class="select" id="am-user" name="userId" required>' + opts + '</select><div class="hint">添加后成员会立即出现在其会话列表中。</div></div></div>' +
        '<div class="modal-foot"><button type="button" class="btn" data-act="modal-close">取消</button><button type="submit" class="btn primary">添加</button></div>' +
      '</form>'
    );
  }

  /* ---------- Media ---------- */
  function renderMedia() {
    const tabs = [['', '全部'], ['image', '图片'], ['video', '视频'], ['audio', '音频'], ['file', '文件'], ['apk', 'APK']].map(function (t) {
      return '<button class="tab' + (S.mediaKind === t[0] ? ' active' : '') + '" data-act="media-kind" data-kind="' + t[0] + '">' + t[1] + '</button>';
    }).join('');
    const cards = S.media.map(function (m) {
      const isImg = (m.mime || '').indexOf('image/') === 0;
      const isVid = (m.mime || '').indexOf('video/') === 0;
      const dur = fmtDuration(m.duration);
      const ic = mediaIconName(m.mime);
      let thumb;
      if (m.encrypted) thumb = '<div class="placeholder">' + icon('lock', 30) + '<span>E2EE</span></div>';
      else if (isImg) thumb = '<img src="' + escAttr(m.url) + '" alt="' + escAttr(m.filename) + '" loading="lazy">';
      else thumb = '<div class="placeholder">' + icon(ic, 30) + '<span>' + (isVid ? 'VIDEO' : ic === 'music' ? 'AUDIO' : 'FILE') + '</span></div>';
      return '<div class="card media-card">' +
        '<div class="media-thumb" data-act="media-preview" data-id="' + m.id + '" style="cursor:pointer">' + thumb + (dur ? '<span class="dur">' + dur + '</span>' : '') + '</div>' +
        '<div class="media-body">' +
          '<div class="name" title="' + escAttr(m.filename) + '">' + esc(m.filename) + '</div>' +
          '<div class="meta"><span>' + esc(fmtBytes(m.size)) + '</span><span>·</span><span>' + esc((m.mime || '').split(';')[0]) + '</span></div>' +
          '<div class="meta"><span>@' + esc(m.owner ? m.owner.username : '?') + '</span><span>·</span><span>' + esc(timeAgo(m.createdAt)) + '</span><span>·</span><span>' + (m.messageCount || 0) + ' 处引用</span></div>' +
          '<div class="actions">' +
            '<button class="btn xs" data-act="media-preview" data-id="' + m.id + '">' + icon(m.encrypted ? 'lock' : 'eye', 12) + (m.encrypted ? '详情' : '预览') + '</button>' +
            (S.user.isSuperAdmin ? '<button class="btn xs soft-danger" data-act="media-delete" data-id="' + m.id + '">' + icon('trash', 12) + '删除</button>' : '') +
          '</div>' +
        '</div>' +
      '</div>';
    }).join('');
    const limit = 36;
    return '' +
      '<div class="toolbar">' +
        '<div class="toolbar-left">' +
          '<div class="tabs">' + tabs + '</div>' +
          '<form data-form="media-search" class="row"><div class="search-box">' + icon('search', 15) + '<input class="input" name="q" value="' + escAttr(S.mediaQ) + '" placeholder="搜索文件名或上传者，回车确认"></div><button class="btn sm" type="submit">搜索</button>' + (S.mediaQ ? '<button class="btn ghost sm" type="button" data-act="clear-media-search">清除</button>' : '') + '</form>' +
        '</div>' +
        '<div class="toolbar-right"><span class="result-count">共 ' + S.mediaTotal + ' 个文件</span></div>' +
      '</div>' +
      (S.media.length
        ? '<div class="media-grid">' + cards + '</div>' + (S.mediaTotal > limit ? '<div class="card" style="margin-top:14px">' + pager(S.mediaTotal, S.mediaOffset, limit, 'page-media') + '</div>' : '')
        : '<div class="card"><div class="empty"><div class="glyph">图</div><div class="t">媒体库是空的</div><div class="s">用户发送图片、视频或文件后会出现在这里</div></div></div>');
  }

  function openMediaPreview(id) {
    const m = S.media.find(function (x) { return x.id === Number(id); });
    if (!m) return;
    let body;
    const mime = m.mime || '';
    if (m.encrypted) body = '<div style="padding:34px 22px;color:#d9dfd7;text-align:center"><div style="margin-bottom:10px">' + icon('lock', 34) + '</div><div style="font-size:13px;margin-bottom:8px">' + esc(m.filename) + '</div><div style="font-size:12px;color:#aeb9b1;line-height:1.7">端到端加密媒体<br>仅收发双方设备可解密，管理后台无法预览内容</div></div>';
    else if (mime.indexOf('image/') === 0) body = '<img src="' + escAttr(m.url) + '" alt="' + escAttr(m.filename) + '">';
    else if (mime.indexOf('video/') === 0) body = '<video src="' + escAttr(m.url) + '" controls autoplay></video>';
    else if (mime.indexOf('audio/') === 0 || mime.indexOf('application/ogg') === 0) body = '<audio src="' + escAttr(m.url) + '" controls></audio>';
    else body = '<div style="padding:34px 22px;color:#d9dfd7;text-align:center"><div style="margin-bottom:10px">' + icon('file', 34) + '</div><div style="font-size:13px;margin-bottom:12px">' + esc(m.filename) + '</div><a class="btn sm" href="' + escAttr(m.url) + '" target="_blank" rel="noopener">' + icon('download', 13) + '打开 / 下载文件</a></div>';
    openModal(
      '<div class="modal-head"><div><h3>' + esc(m.filename) + '</h3><div class="sub">' + esc(mime) + ' · ' + fmtBytes(m.size) + (m.width && m.height ? ' · ' + m.width + '×' + m.height : '') + ' · @' + esc(m.owner ? m.owner.username : '') + '</div></div><button class="icon-btn" data-act="modal-close">' + icon('x', 18) + '</button></div>' +
      '<div class="modal-body"><div class="media-preview">' + body + '</div><div class="muted" style="font-size:11.5px;margin-top:10px">上传于 ' + esc(fmtFullDate(m.createdAt)) + ' · 被 ' + (m.messageCount || 0) + ' 条消息引用</div></div>' +
      '<div class="modal-foot">' + (m.encrypted ? '' : '<a class="btn sm" href="' + escAttr(m.url) + '" target="_blank" rel="noopener">' + icon('download', 13) + '新窗口打开</a>') + (S.user.isSuperAdmin ? '<button class="btn sm soft-danger" data-act="media-delete" data-id="' + m.id + '">' + icon('trash', 13) + '删除文件</button>' : '') + '<button class="btn sm" data-act="modal-close">关闭</button></div>',
      'wide'
    );
  }

  /* ---------- Versions ---------- */
  function renderVersions() {
    const isSuper = !!S.user.isSuperAdmin;
    const maxCode = S.versions.reduce(function (m, v) { return Math.max(m, Number(v.versionCode) || 0); }, 0);
    const suggestedCode = maxCode ? maxCode + 1 : 7428;
    const up = S.upload;
    const dzInner = up.file
      ? '<div style="font-weight:600;font-size:12.5px;word-break:break-all">' + esc(up.file.name) + '</div><div class="dz-sub">' + fmtBytes(up.file.size) + ' · 点击可重新选择</div>'
      : icon('upload', 22) + '<div class="dz-title">点击选择 APK 文件</div><div class="dz-sub">或拖拽到此处 · 最大 2GB</div>';
    const list = S.versions.map(function (v, idx) {
      const latest = idx === 0;
      return '<div class="version-item">' +
        '<div class="v-head">' +
          '<span class="v-code">v' + esc(v.versionName) + '</span>' +
          '<span class="pill slate">build ' + v.versionCode + '</span>' +
          (v.published ? '<span class="pill green"><span class="dot-live"></span>已发布</span>' : '<span class="pill amber">草稿</span>') +
          (v.mandatory ? '<span class="pill clay">强制更新</span>' : '') +
          (latest && v.published ? '<span class="pill gray">最新版</span>' : '') +
          '<span class="muted" style="margin-left:auto;font-size:11.5px">' + esc(timeAgo(v.createdAt)) + '</span>' +
        '</div>' +
        '<div class="v-meta">' +
          '<span>APK ' + fmtBytes(v.size) + '</span>' +
          '<span>SHA-256 ' + esc(String(v.sha256 || '').slice(0, 16)) + '…</span>' +
          (v.createdByName ? '<span>发布者 @' + esc(v.createdByName) + '</span>' : '') +
          '<span>' + esc(fmtDate(v.createdAt)) + '</span>' +
        '</div>' +
        (v.changelog ? '<div class="v-log">' + esc(v.changelog) + '</div>' : '') +
        '<div class="v-actions">' +
          (v.published && v.url ? '<a class="btn xs" href="' + escAttr(v.url) + '" target="_blank" rel="noopener">' + icon('download', 12) + '下载 APK</a>' : '') +
          (isSuper ? '<button class="btn xs" data-act="version-toggle" data-id="' + v.id + '" data-published="' + (v.published ? '1' : '0') + '">' + (v.published ? '撤回发布' : '发布') + '</button>' : '') +
          (isSuper ? '<button class="btn xs soft-danger" data-act="version-delete" data-id="' + v.id + '">' + icon('trash', 12) + '删除</button>' : '') +
        '</div>' +
      '</div>';
    }).join('') || '<div class="empty"><div class="glyph">版</div><div class="t">还没有发布版本</div><div class="s">在左侧上传 APK 并填写版本信息</div></div>';

    return '' +
      '<div class="grid side-main">' +
        '<div class="card card-pad">' +
          '<div class="between" style="margin-bottom:14px"><h3 style="font-size:16px">发布新版本</h3>' + (isSuper ? '' : '<span class="pill amber">仅超级管理员</span>') + '</div>' +
          '<form data-form="version-create">' +
            '<div class="field"><label>APK 安装包</label><label class="dropzone" id="dropzone"><input type="file" id="apk-file" accept=".apk,application/vnd.android.package-archive" data-upload="apk"><div id="dz-content">' + dzInner + '</div></label></div>' +
            '<div class="progress" id="up-progress"><i></i></div>' +
            '<div class="grid cols-2" style="gap:0 12px">' +
              '<div class="field"><label for="v-code">版本号 versionCode</label><input class="input" id="v-code" name="versionCode" type="number" min="1" value="' + suggestedCode + '" required' + (isSuper ? '' : ' disabled') + '></div>' +
              '<div class="field"><label for="v-name">版本名 versionName</label><input class="input" id="v-name" name="versionName" placeholder="例如 13.4.6-v28" maxlength="64" required' + (isSuper ? '' : ' disabled') + '></div>' +
            '</div>' +
            '<div class="field"><label for="v-log">更新说明</label><textarea class="textarea" id="v-log" name="changelog" placeholder="本次更新内容，将显示在客户端更新弹窗中" maxlength="6000"' + (isSuper ? '' : ' disabled') + '></textarea></div>' +
            '<div class="switch-row"><div><div class="title">强制更新</div><div class="desc">客户端低于此版本时必须更新后才能继续使用。</div></div><label class="switch"><input id="v-mand" name="mandatory" type="checkbox"' + (isSuper ? '' : ' disabled') + '><span></span></label></div>' +
            '<div class="switch-row" style="margin-bottom:12px"><div><div class="title">立即发布</div><div class="desc">关闭则保存为草稿，客户端检测不到该版本。</div></div><label class="switch"><input id="v-pub" name="published" type="checkbox" checked' + (isSuper ? '' : ' disabled') + '><span></span></label></div>' +
            '<button class="btn primary fill" type="submit" id="version-submit"' + (isSuper ? '' : ' disabled') + '>' + icon('rocket', 15) + '上传并发布</button>' +
            '<div class="steps-hint">发布后客户端会在启动或手动检查更新时通过 <code>/api/v1/app/update?versionCode=…</code> 检测到此版本；下载地址由服务端记录 SHA-256 校验值。</div>' +
          '</form>' +
        '</div>' +
        '<div class="card">' +
          '<div class="card-head"><h3>版本记录</h3><span class="aside">共 ' + S.versions.length + ' 个版本</span></div>' +
          list +
        '</div>' +
      '</div>';
  }

  function uploadApk(file, onProgress) {
    return new Promise(function (resolve, reject) {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', '/api/v1/media');
      xhr.setRequestHeader('Authorization', 'Bearer ' + S.token);
      xhr.setRequestHeader('x-file-name', encodeURIComponent(file.name));
      xhr.setRequestHeader('Content-Type', 'application/vnd.android.package-archive');
      xhr.upload.onprogress = function (e) { if (e.lengthComputable) onProgress(e.loaded / e.total); };
      xhr.onload = function () {
        if (xhr.status === 401) { clearSession(); renderLogin('登录已过期'); reject(new Error('登录已失效')); return; }
        if (xhr.status >= 200 && xhr.status < 300) {
          try { resolve(JSON.parse(xhr.responseText)); }
          catch (e) { reject(new Error('上传响应解析失败')); }
        } else {
          let msg = '上传失败（' + xhr.status + '）';
          try { const j = JSON.parse(xhr.responseText); if (j && j.error && j.error.message) msg = j.error.message; } catch (e) { /* ignore */ }
          reject(new Error(msg));
        }
      };
      xhr.onerror = function () { reject(new Error('上传失败：网络错误')); };
      xhr.send(file);
    });
  }

  /* ---------- Logs ---------- */
  function renderLogs() {
    const limit = 60;
    const rows = S.logs.map(function (l) {
      const short = String(l.action || '').split('.').slice(-1)[0];
      return '<tr>' +
        '<td class="nowrap" style="font-variant-numeric:tabular-nums"><div>' + esc(fmtDate(l.createdAt)) + '</div><div class="cell-sub">' + esc(fmtFullDate(l.createdAt)) + '</div></td>' +
        '<td>' + (l.actorId ? '<div class="user-cell">' + avatar(l.actorUsername || 'U', l.actorId, 'sm') + '<span class="name">' + esc(l.actorUsername || ('#' + l.actorId)) + '</span></div>' : '<span class="pill gray">系统</span>') + '</td>' +
        '<td><span class="pill slate">' + esc(short) + '</span><div class="cell-sub">' + esc(l.action) + '</div></td>' +
        '<td style="max-width:520px;overflow-wrap:anywhere"><span class="mono">' + esc(l.detail || '') + '</span></td>' +
        '<td class="num muted">#' + l.id + '</td>' +
      '</tr>';
    }).join('');
    return '' +
      '<div class="toolbar">' +
        '<form class="toolbar-left" data-form="logs-search"><div class="search-box">' + icon('search', 15) + '<input class="input" name="action" value="' + escAttr(S.logsAction) + '" placeholder="按操作类型筛选，如 user / chat / version"></div><button class="btn sm" type="submit">筛选</button>' + (S.logsAction ? '<button class="btn ghost sm" type="button" data-act="clear-logs-filter">清除</button>' : '') + '</form>' +
        '<div class="toolbar-right"><span class="result-count">共 ' + S.logsTotal + ' 条记录</span></div>' +
      '</div>' +
      '<div class="card">' +
        '<div class="table-wrap">' +
          (S.logs.length
            ? '<table class="data"><thead><tr><th>时间</th><th>操作者</th><th>类型</th><th>详情</th><th>ID</th></tr></thead><tbody>' + rows + '</tbody></table>'
            : '<div class="empty"><div class="glyph">录</div><div class="t">暂无审计记录</div><div class="s">管理员登录与修改操作会记录在这里</div></div>') +
        '</div>' +
        (S.logsTotal > limit ? pager(S.logsTotal, S.logsOffset, limit, 'page-logs') : '') +
      '</div>';
  }

  /* ---------- Settings ---------- */
  function renderSettings() {
    const cfg = S.settings;
    const isSuper = !!S.user.isSuperAdmin;
    const toggle = function (id, key, title, desc) {
      const on = cfg && cfg[key];
      return '<div class="switch-row"><div><div class="title">' + title + '</div><div class="desc">' + desc + '</div></div>' +
        '<label class="switch"><input type="checkbox" id="' + id + '" data-setting="' + key + '"' + (on ? ' checked' : '') + (isSuper ? '' : ' disabled') + '><span></span></label></div>';
    };
    const host = location.host;
    return '' +
      '<div class="grid main-side">' +
        '<div class="section-stack">' +
          '<div class="card">' +
            '<div class="card-head"><h3>审计与记录策略</h3>' + (isSuper ? '<span class="pill green">可修改</span>' : '<span class="pill amber">仅超级管理员可修改</span>') + '</div>' +
            '<div class="card-pad" style="padding-top:6px;padding-bottom:8px">' +
              toggle('s-adminViewDeleted', 'adminViewDeleted', '查看已删除消息', '管理员在后台可以查看已删除消息的元数据与旧版明文内容；v29 端到端加密消息的正文仍不可解密。关闭后已删除内容不再展示。') +
              toggle('s-adminViewDm', 'adminViewDm', '查看私聊记录', '允许管理员在后台查看一对一私聊的聊天记录。关闭后私聊会话仍会显示基础信息，但无法打开消息内容。') +
              toggle('s-adminViewGroupChats', 'adminViewGroupChats', '查看群组与频道记录', '允许管理员在后台查看群组与频道的消息记录。') +
              toggle('s-deleteKeepOriginal', 'deleteKeepOriginal', '删除时保留原文', '用户或管理员删除消息时保留原记录（加密消息保留密文），仅标记为已删除。关闭后删除会立即清空服务器上的正文/密文与媒体，无法恢复。') +
              toggle('s-editHistoryPublic', 'editHistoryPublic', '公开编辑历史', '客户端消息详情中可查看编辑历史。') +
            '</div>' +
            (isSuper ? '<div style="padding:0 22px 20px"><button class="btn primary" data-act="settings-save">' + icon('shield', 14) + '保存设置</button><span class="muted" style="font-size:11.5px;margin-left:10px">上次更新：' + esc(cfg && cfg.updatedAt ? fmtDate(cfg.updatedAt) : '—') + '</span></div>' : '') +
          '</div>' +
          '<div class="card">' +
            '<div class="card-head"><h3>传输加密与证书</h3>' + (S.serverTls ? '<span class="pill green"><span class="dot-live"></span>TLS 已启用</span>' : '<span class="pill amber">未启用</span>') + '</div>' +
            '<div class="card-pad">' +
              '<p style="font-size:13px;line-height:1.8;color:var(--ink-2)">服务端已使用自签 CA 签发的 TLS 证书，客户端通过内置 CA 进行证书固定（Certificate Pinning），防止局域网内抓包与中间人篡改。客户端服务器地址使用 <span class="mono">https://' + esc(host) + '</span>，WebSocket 自动升级为 <span class="mono">wss://</span>。</p>' +
              '<div class="row wrap" style="margin-top:14px"><a class="btn sm" href="/admin/ca.pem">' + icon('download', 14) + '下载 CA 根证书 (PEM)</a><span class="muted" style="font-size:11.5px">用于其他设备或工具信任此服务器</span></div>' +
              '<div style="margin-top:16px;padding:12px 14px;background:var(--amber-soft);border:1px solid #e2d4b5;border-radius:9px;font-size:12px;line-height:1.75;color:#6f5321"><b>加密说明：</b>v29 起消息正文与媒体在客户端完成端到端加密（ECDH P-256 + AES-256-GCM），服务器只保存密文与公钥，管理员也无法解密新消息；后台仍可管理用户、会话、成员、删除/恢复/彻底清除记录及删除媒体。v28 及以前的旧消息保持旧版明文存储。TLS + 证书固定继续保护传输链路。</div>' +
            '</div>' +
          '</div>' +
        '</div>' +
        '<div class="section-stack">' +
          '<div class="card">' +
            '<div class="card-head"><h3>当前账号</h3></div>' +
            '<div class="card-pad">' +
              '<div class="user-cell">' + avatar(S.user.displayName || S.user.username, S.user.id, 'lg') + '<div><div class="name" style="font-family:var(--serif);font-size:18px">' + esc(S.user.displayName || S.user.username) + '</div><div class="handle">@' + esc(S.user.username) + ' · ID ' + S.user.id + '</div></div></div>' +
              '<div class="row wrap" style="margin-top:14px">' + (S.user.isSuperAdmin ? '<span class="pill clay">超级管理员</span>' : '<span class="pill slate">管理员</span>') + '</div>' +
            '</div>' +
          '</div>' +
          '<div class="card">' +
            '<div class="card-head"><h3>访问地址</h3></div>' +
            '<dl class="kv-grid">' +
              '<dt>管理后台</dt><dd>' + esc(location.origin + '/admin') + '</dd>' +
              '<dt>接口基址</dt><dd>' + esc(location.origin + '/api/v1') + '</dd>' +
              '<dt>自动更新接口</dt><dd>/api/v1/app/update</dd>' +
              '<dt>实时连接</dt><dd>' + esc((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/api/v1/ws') + '</dd>' +
            '</dl>' +
          '</div>' +
          '<div class="card">' +
            '<div class="card-head"><h3>快捷入口</h3></div>' +
            '<div class="list-plain">' +
              '<a class="list-row" href="#users" style="color:inherit"><span class="pill green">用户</span><div class="grow"><div class="title">成员与权限</div></div></a>' +
              '<a class="list-row" href="#versions" style="color:inherit"><span class="pill clay">版本</span><div class="grow"><div class="title">发布自动更新</div></div></a>' +
              '<a class="list-row" href="#logs" style="color:inherit"><span class="pill slate">日志</span><div class="grow"><div class="title">查看操作审计</div></div></a>' +
            '</div>' +
          '</div>' +
        '</div>' +
      '</div>';
  }

  /* ---------- Modal / confirm ---------- */
  function openModal(html, size) {
    modalRoot.innerHTML = '<div class="modal-overlay" data-act="modal-overlay"><div class="modal' + (size === 'wide' ? ' wide' : '') + '" role="dialog" aria-modal="true">' + html + '</div></div>';
  }
  function closeModal() {
    modalRoot.innerHTML = '';
    pendingConfirm = null;
  }
  function askConfirm(title, text, yesLabel, fn) {
    pendingConfirm = fn;
    openModal(
      '<div class="modal-head"><div><h3>' + esc(title) + '</h3></div><button type="button" class="icon-btn" data-act="modal-close">' + icon('x', 18) + '</button></div>' +
      '<div class="modal-body"><div class="confirm-text">' + text + '</div></div>' +
      '<div class="modal-foot"><button type="button" class="btn" data-act="modal-close">取消</button><button type="button" class="btn danger" data-act="confirm-yes">' + esc(yesLabel) + '</button></div>'
    );
  }

  /* ---------- Loading ---------- */
  async function ensureUser() {
    if (S.user && S.token) return true;
    if (!S.token) return false;
    try {
      const r = await api('/users/me');
      S.user = r.user || r;
      localStorage.setItem('mygram_admin_user', JSON.stringify(S.user));
      return true;
    } catch (e) {
      return false;
    }
  }

  async function fetchUsers() {
    const r = await api('/admin/users?q=' + encodeURIComponent(S.usersQ));
    S.users = r.users || [];
  }
  async function fetchChats() {
    const limit = 40;
    const params = '?limit=' + limit + '&offset=' + S.chatOffset + (S.chatKind ? '&kind=' + encodeURIComponent(S.chatKind) : '') + (S.chatQ ? '&q=' + encodeURIComponent(S.chatQ) : '');
    const r = await api('/admin/chats' + params);
    S.chats = r.chats || [];
    S.chatTotal = r.total || 0;
    if (r.config) S.settings = r.config;
  }
  async function fetchChatDetail() {
    const id = S.chatId;
    const detail = await api('/admin/chats/' + id);
    S.chatDetail = detail;
    const qs = '?limit=80' + (S.chatMsgQ ? '&q=' + encodeURIComponent(S.chatMsgQ) : '');
    const mr = await api('/admin/chats/' + id + '/messages' + qs);
    S.chatMessages = mr.messages || [];
    S.chatHasMore = !!mr.hasMore;
    S.chatMsgTotal = typeof mr.total === 'number' ? mr.total : S.chatMessages.length;
    S.chatDetail.total = mr.total || 0;
    S.chatDetail.chat.messageCount = (detail.chat && detail.chat.messageCount) || S.chatDetail.total;
  }
  async function loadOlderMessages() {
    if (!S.chatHasMore || !S.chatMessages.length) return;
    const beforeId = S.chatMessages[0].id;
    const qs = '?limit=80&beforeId=' + beforeId + (S.chatMsgQ ? '&q=' + encodeURIComponent(S.chatMsgQ) : '');
    const mr = await api('/admin/chats/' + S.chatId + '/messages' + qs);
    S.chatMessages = (mr.messages || []).concat(S.chatMessages);
    S.chatHasMore = !!mr.hasMore;
  }
  async function fetchMedia() {
    const limit = 36;
    const params = '?limit=' + limit + '&offset=' + S.mediaOffset + (S.mediaKind ? '&kind=' + encodeURIComponent(S.mediaKind) : '') + (S.mediaQ ? '&q=' + encodeURIComponent(S.mediaQ) : '');
    const r = await api('/admin/media' + params);
    S.media = r.media || [];
    S.mediaTotal = r.total || 0;
  }
  async function fetchLogs() {
    const limit = 60;
    const params = '?limit=' + limit + '&offset=' + S.logsOffset + (S.logsAction ? '&action=' + encodeURIComponent(S.logsAction) : '');
    const r = await api('/admin/audit/logs' + params);
    S.logs = r.logs || [];
    S.logsTotal = r.total || 0;
  }

  async function loadView() {
    if (!S.token) { renderLogin(); return; }
    S.loading = true;
    S.error = '';
    renderShell();
    try {
      switch (S.view) {
        case 'overview': S.overview = await api('/admin/overview'); S.serverTls = !!(S.overview.server && S.overview.server.tls); break;
        case 'users': await fetchUsers(); break;
        case 'chats': if (S.chatId) await fetchChatDetail(); else await fetchChats(); break;
        case 'media': await fetchMedia(); break;
        case 'logs': await fetchLogs(); break;
        case 'versions': { const r = await api('/admin/versions'); S.versions = r.versions || []; break; }
        case 'settings': S.settings = await api('/admin/audit/config'); break;
        default: S.view = 'overview'; S.overview = await api('/admin/overview'); S.serverTls = !!(S.overview.server && S.overview.server.tls);
      }
    } catch (e) {
      if (e.status !== 401) S.error = e.message || String(e);
    }
    S.loading = false;
    if (S.token) renderShell();
  }

  async function handleRoute() {
    if (!S.token) { renderLogin(); return; }
    if (!S.user) {
      app.innerHTML = '<div class="boot">正在验证身份…</div>';
      try {
        const r = await api('/users/me');
        S.user = r.user || r;
        localStorage.setItem('mygram_admin_user', JSON.stringify(S.user));
      } catch (e) {
        if (S.token) renderLogin(e.message || '无法验证身份');
        return;
      }
    }
    const raw = (location.hash || '#overview').replace(/^#\/?/, '');
    const parts = raw.split('/');
    const view = parts[0] || 'overview';
    const valid = ['overview', 'users', 'chats', 'media', 'logs', 'versions', 'settings'];
    S.view = valid.indexOf(view) >= 0 ? view : 'overview';
    S.chatId = (S.view === 'chats' && parts[1]) ? Number(parts[1]) : null;
    if (S.view === 'chats' && S.chatId) { S.chatMsgQ = ''; S.chatMessages = []; S.chatHasMore = false; S.chatDetail = null; }
    S.sidebarOpen = false;
    modalRoot.innerHTML = '';
    await loadView();
  }

  /* ---------- Event handlers ---------- */
  document.addEventListener('click', async function (e) {
    const el = e.target.closest('[data-act]');
    if (!el) return;
    const act = el.dataset.act;
    if (act === 'modal-overlay') {
      if (e.target === el) closeModal();
      return;
    }
    if (act === 'nav' || act === 'close-sidebar' || act === 'toggle-sidebar') {
      if (act === 'toggle-sidebar') { e.preventDefault(); S.sidebarOpen = !S.sidebarOpen; renderShell(); return; }
      if (act === 'close-sidebar') { e.preventDefault(); S.sidebarOpen = false; renderShell(); return; }
      S.sidebarOpen = false;
      if (el.getAttribute('href') === location.hash) { e.preventDefault(); loadView(); }
      return;
    }
    if (act === 'logout') { e.preventDefault(); logout(); return; }
    if (act === 'modal-close') { e.preventDefault(); closeModal(); return; }
    if (act === 'confirm-yes') {
      e.preventDefault();
      const fn = pendingConfirm;
      closeModal();
      if (fn) {
        try { await fn(); } catch (err) { toast(err.message || String(err), 'error'); }
      }
      return;
    }
    if (act === 'retry') { e.preventDefault(); loadView(); return; }
    if (act === 'refresh') { e.preventDefault(); loadView(); return; }
    if (act === 'clear-users-search') { e.preventDefault(); S.usersQ = ''; await loadView(); return; }
    if (act === 'clear-chats-search') { e.preventDefault(); S.chatQ = ''; S.chatOffset = 0; await loadView(); return; }
    if (act === 'clear-msg-search') { e.preventDefault(); S.chatMsgQ = ''; S.chatMessages = []; S.chatHasMore = false; await loadView(); return; }
    if (act === 'clear-media-search') { e.preventDefault(); S.mediaQ = ''; S.mediaOffset = 0; await loadView(); return; }
    if (act === 'clear-logs-filter') { e.preventDefault(); S.logsAction = ''; S.logsOffset = 0; await loadView(); return; }
    if (act === 'page-logs') { S.logsOffset = Number(el.dataset.offset) || 0; await loadView(); return; }

    if (act === 'edit-user') { e.preventDefault(); openUserModal(el.dataset.id); return; }

    if (act === 'chat-kind') {
      S.chatKind = el.dataset.kind || ''; S.chatOffset = 0; await loadView(); return;
    }
    if (act === 'page-chats') {
      S.chatOffset = Number(el.dataset.offset) || 0; await loadView(); return;
    }
    if (act === 'msg-older') {
      el.disabled = true;
      try { await loadOlderMessages(); renderShell(); } catch (err) { toast(err.message || String(err), 'error'); }
      return;
    }
    if (act === 'msg-delete') {
      const id = Number(el.dataset.id);
      askConfirm('删除这条消息？', '消息将从所有成员的会话中消失，并记录到审计日志。<br>当前策略：' + ((S.settings && S.settings.deleteKeepOriginal) ? '服务端保留原文，管理员可恢复。' : '服务端将清空消息正文与媒体，无法恢复。'), '删除消息', async function () {
        await api('/admin/messages/' + id, { method: 'DELETE' });
        toast('消息已删除');
        await loadView();
      });
      return;
    }
    if (act === 'msg-purge') {
      const id = Number(el.dataset.id);
      askConfirm('彻底清除消息内容？', '将清空该消息的正文与媒体引用，并删除所有历史版本。<b>此操作不可恢复。</b>', '彻底清除', async function () {
        await api('/admin/messages/' + id + '?purge=true', { method: 'DELETE' });
        toast('消息内容已彻底清除');
        await loadView();
      });
      return;
    }
    if (act === 'msg-restore') {
      const id = Number(el.dataset.id);
      await api('/admin/messages/' + id + '/restore', { method: 'POST' });
      toast('消息已恢复');
      await loadView();
      return;
    }
    if (act === 'edit-chat') { e.preventDefault(); openChatEditModal(); return; }
    if (act === 'add-member') { e.preventDefault(); await openAddMemberModal(); return; }
    if (act === 'delete-chat') {
      e.preventDefault();
      const chat = S.chatDetail && S.chatDetail.chat;
      if (!chat) return;
      askConfirm('删除聊天「' + esc(chat.title) + '」？', '将同时删除该聊天的所有消息、成员关系和已保存的消息版本，此操作不可恢复。媒体文件仍保留在媒体库中，可在媒体库单独清理。', '删除聊天', async function () {
        await api('/admin/chats/' + chat.id, { method: 'DELETE' });
        toast('聊天已删除');
        location.hash = 'chats';
      });
      return;
    }
    if (act === 'member-role') {
      const uid = el.dataset.uid; const role = el.dataset.role;
      await api('/admin/chats/' + S.chatId + '/members/' + uid, { method: 'PATCH', body: { role: role } });
      toast(role === 'admin' ? '已设为管理员' : '已设为普通成员');
      await loadView();
      return;
    }
    if (act === 'member-remove') {
      const uid = Number(el.dataset.uid);
      askConfirm('移除该成员？', '成员将离开当前对话，之后可再次添加。', '移除成员', async function () {
        await api('/admin/chats/' + S.chatId + '/members/' + uid, { method: 'DELETE' });
        toast('成员已移除');
        await loadView();
      });
      return;
    }

    if (act === 'media-kind') { S.mediaKind = el.dataset.kind || ''; S.mediaOffset = 0; await loadView(); return; }
    if (act === 'page-media') { S.mediaOffset = Number(el.dataset.offset) || 0; await loadView(); return; }
    if (act === 'media-preview') { e.preventDefault(); openMediaPreview(el.dataset.id); return; }
    if (act === 'preview-media-url') {
      // Open media in new tab; if it's in current media library, show modal instead.
      if (S.view === 'media') {
        const found = S.media.find(function (x) { return x.id === Number(el.dataset.id); });
        if (found) { e.preventDefault(); openMediaPreview(el.dataset.id); return; }
      }
      return;
    }
    if (act === 'media-delete') {
      e.preventDefault();
      const id = Number(el.dataset.id);
      const m = S.media.find(function (x) { return x.id === id; });
      askConfirm('删除媒体文件？', '将删除「' + esc(m ? m.filename : '#' + id) + '」并解除消息中的媒体引用。<b>此操作不可恢复。</b>', '删除文件', async function () {
        await api('/admin/media/' + id, { method: 'DELETE' });
        closeModal();
        toast('媒体文件已删除');
        await loadView();
      });
      return;
    }

    if (act === 'version-toggle') {
      const id = Number(el.dataset.id);
      const wasPublished = el.dataset.published === '1';
      await api('/admin/versions/' + id, { method: 'PATCH', body: { published: !wasPublished } });
      toast(wasPublished ? '已撤回发布' : '版本已发布');
      await loadView();
      return;
    }
    if (act === 'version-delete') {
      const id = Number(el.dataset.id);
      askConfirm('删除此版本记录？', '删除后客户端将无法通过自动更新检测到此版本，已上传的 APK 文件仍保留在媒体库中。', '删除版本', async function () {
        await api('/admin/versions/' + id, { method: 'DELETE' });
        toast('版本已删除');
        await loadView();
      });
      return;
    }
    if (act === 'settings-save') {
      const body = {};
      ['adminViewDeleted', 'adminViewDm', 'adminViewGroupChats', 'deleteKeepOriginal', 'editHistoryPublic'].forEach(function (k) {
        const cb = document.querySelector('[data-setting="' + k + '"]');
        if (cb) body[k] = cb.checked;
      });
      S.settings = await api('/admin/audit/config', { method: 'PUT', body: body });
      toast('设置已保存');
      await loadView();
      return;
    }
  });

  document.addEventListener('submit', async function (e) {
    const form = e.target.closest('form[data-form]');
    if (!form) return;
    e.preventDefault();
    const type = form.dataset.form;
    const fd = new FormData(form);
    try {
      if (type === 'login') {
        const btn = form.querySelector('button[type="submit"]');
        if (btn) { btn.disabled = true; btn.textContent = '正在登录…'; }
        loginErrorText = '';
        try {
          const r = await api('/auth/login', { method: 'POST', body: { identifier: String(fd.get('identifier') || '').trim(), password: String(fd.get('password') || '') }, noAuthRedirect: true });
          if (!r.token || !r.user) throw new Error('登录响应异常');
          saveSession(r.token, r.user);
          if (!r.user.isAdmin && !r.user.isSuperAdmin) { renderDenied(); return; }
          history.replaceState(null, '', '#overview');
          await handleRoute();
        } catch (err) {
          if (btn) { btn.disabled = false; btn.textContent = '登录'; }
          if (err.status === 401) {
            loginErrorText = '账号或密码错误，或账号已被管理员停用';
            renderLogin(loginErrorText);
          } else {
            loginErrorText = err.message || '登录失败';
            const box = document.getElementById('login-error');
            if (box) { box.textContent = loginErrorText; box.classList.add('show'); }
          }
        }
        return;
      }
      if (type === 'users-search') {
        S.usersQ = String(fd.get('q') || '').trim();
        await loadView();
        return;
      }
      if (type === 'chats-search') {
        S.chatQ = String(fd.get('q') || '').trim();
        S.chatOffset = 0;
        await loadView();
        return;
      }
      if (type === 'msg-search') {
        S.chatMsgQ = String(fd.get('q') || '').trim();
        S.chatMessages = []; S.chatHasMore = false;
        await loadView();
        return;
      }
      if (type === 'media-search') {
        S.mediaQ = String(fd.get('q') || '').trim();
        S.mediaOffset = 0;
        await loadView();
        return;
      }
      if (type === 'logs-search') {
        S.logsAction = String(fd.get('action') || '').trim();
        S.logsOffset = 0;
        await loadView();
        return;
      }
      if (type === 'user-edit') {
        const id = Number(form.dataset.id);
        const body = {
          displayName: String(fd.get('displayName') || '').trim(),
          isAdmin: !!form.querySelector('#ue-admin').checked,
          isSuperAdmin: !!form.querySelector('#ue-super').checked,
          isBanned: !!form.querySelector('#ue-ban').checked
        };
        const pass = String(fd.get('password') || '');
        if (pass) body.password = pass;
        const r = await api('/admin/users/' + id, { method: 'PATCH', body: body });
        closeModal();
        if (id === S.user.id && r.user) {
          S.user = r.user;
          localStorage.setItem('mygram_admin_user', JSON.stringify(S.user));
        }
        toast('用户信息已更新');
        await loadView();
        return;
      }
      if (type === 'chat-edit') {
        const id = Number(form.dataset.id);
        const body = {
          title: String(fd.get('title') || '').trim(),
          about: String(fd.get('about') || '').trim(),
          ttlPeriod: Number(fd.get('ttlPeriod') || 0)
        };
        const unameEl = form.querySelector('#ce-username');
        if (unameEl) body.username = String(fd.get('username') || '').trim();
        await api('/admin/chats/' + id, { method: 'PATCH', body: body });
        closeModal();
        toast('聊天资料已更新');
        await loadView();
        return;
      }
      if (type === 'member-add') {
        const id = Number(form.dataset.id);
        const userId = Number(fd.get('userId'));
        await api('/admin/chats/' + id + '/members', { method: 'POST', body: { userId: userId } });
        closeModal();
        toast('成员已添加');
        await loadView();
        return;
      }
      if (type === 'version-create') {
        if (!S.user.isSuperAdmin) throw new Error('仅超级管理员可发布版本');
        const fileInput = form.querySelector('#apk-file');
        const file = S.upload.file || (fileInput && fileInput.files && fileInput.files[0]);
        if (!file) throw new Error('请先选择 APK 文件');
        if (!/\.apk$/i.test(file.name)) throw new Error('请选择 .apk 文件');
        const versionCode = Number(fd.get('versionCode'));
        const versionName = String(fd.get('versionName') || '').trim();
        if (!versionCode || versionCode < 1) throw new Error('版本号必须为正整数');
        if (!versionName) throw new Error('请填写版本名');
        const submitBtn = form.querySelector('#version-submit');
        const progress = document.getElementById('up-progress');
        const bar = progress ? progress.querySelector('i') : null;
        if (progress) progress.classList.add('show');
        if (submitBtn) { submitBtn.disabled = true; submitBtn.textContent = '正在上传 APK…'; }
        const media = await uploadApk(file, function (p) {
          const pct = Math.round(p * 100);
          if (bar) bar.style.width = pct + '%';
          if (submitBtn) submitBtn.textContent = '正在上传 APK… ' + pct + '%';
        });
        if (submitBtn) submitBtn.textContent = '正在创建版本…';
        const payload = {
          versionCode: versionCode,
          versionName: versionName,
          changelog: String(fd.get('changelog') || ''),
          mandatory: !!form.querySelector('#v-mand').checked,
          mediaId: media.id,
          published: !!form.querySelector('#v-pub').checked
        };
        await api('/admin/versions', { method: 'POST', body: payload });
        S.upload.file = null;
        toast('版本已创建' + (payload.published ? '并发布' : '（草稿）'));
        await loadView();
        return;
      }
    } catch (err) {
      if (err && err.status === 401) return;
      toast((err && err.message) || String(err), 'error');
      if (type === 'login') {
        const btn = form.querySelector('button[type="submit"]');
        if (btn) { btn.disabled = false; btn.textContent = '登录'; }
      }
      if (type === 'version-create') {
        const btn = form.querySelector('#version-submit');
        if (btn) { btn.disabled = false; btn.innerHTML = icon('rocket', 15) + '上传并发布'; }
        const progress = document.getElementById('up-progress');
        if (progress) progress.classList.remove('show');
      }
    }
  });

  document.addEventListener('change', function (e) {
    const el = e.target;
    if (el.matches('input[data-upload="apk"]')) {
      const f = el.files && el.files[0];
      if (f) {
        S.upload.file = f;
        const dz = document.getElementById('dz-content');
        if (dz) dz.innerHTML = '<div style="font-weight:600;font-size:12.5px;word-break:break-all">' + esc(f.name) + '</div><div class="dz-sub">' + fmtBytes(f.size) + ' · 点击可重新选择</div>';
        const nameEl = document.getElementById('v-name');
        if (nameEl && !nameEl.value) {
          const m = f.name.match(/(\d+\.\d+\.\d+(?:[-_][A-Za-z0-9.]+)?)/);
          if (m) nameEl.value = m[1];
        }
      }
    }
  });

  document.addEventListener('keydown', function (e) {
    if (e.key === 'Escape') {
      if (modalRoot.innerHTML) closeModal();
      else if (S.sidebarOpen) { S.sidebarOpen = false; renderShell(); }
    }
  });

  window.addEventListener('hashchange', function () {
    if (!S.token) return;
    handleRoute();
  });

  /* ---------- Boot ---------- */
  async function boot() {
    if (S.token) {
      const ok = await ensureUser();
      if (ok) { await handleRoute(); return; }
      clearSession();
      renderLogin('登录已过期，请重新登录');
      return;
    }
    renderLogin();
  }
  boot();
})();