// 离线缓存：网络优先但限时，超时或断网先用缓存；网络成功后更新缓存，保证下次离线可用的是新页面
// 改版后记得同步升级版本号：新旧缓存名不同，旧缓存会被整体清掉
const CACHE_NAME = 'salary-book-v10';
const NETWORK_TIMEOUT_MS = 2500;
const CACHE_URLS = [
  './',
  './salary.html',
  './manifest.json',
  './icon-192.png',
  './icon-512.png',
  './icon-512-maskable.png'
];

self.addEventListener('install', event => {
  event.waitUntil(
    caches.open(CACHE_NAME).then(async cache => {
      // 逐个缓存：某个图标或路径暂时拿不到，不至于让整个安装失败、离线功能静默失效；
      // 主页面拿不到则让安装失败，浏览器稍后会重试
      await Promise.all(CACHE_URLS.map(url => cache.add(url).catch(() => {})));
      if (!(await cache.match('./salary.html'))) throw new Error('salary.html could not be cached');
    }).then(() => self.skipWaiting())
  );
});

self.addEventListener('activate', event => {
  event.waitUntil(
    caches.keys().then(keys =>
      Promise.all(keys.filter(k => k !== CACHE_NAME).map(k => caches.delete(k)))
    ).then(() => self.clients.claim())
  );
});

// 请求网络并顺手更新缓存；断网时返回 null
async function fetchFromNetwork(request, cache) {
  try {
    // cache: 'no-cache' 跳过浏览器自己的 HTTP 缓存、向服务器重新验证：
    // 否则发布新版后的几分钟内，"网络优先"拿到的仍可能是浏览器缓存的旧页面
    const response = await fetch(request, { cache: 'no-cache' });
    // 只缓存成功的同源响应，避免偶发的 5xx / 404 页面覆盖掉可用的离线副本；
    // 带查询串的请求不另存（匹配时本来就忽略查询串，否则每种查询串都会多存一份整页）
    if (response.ok && response.type === 'basic' && !request.url.includes('?')) await cache.put(request, response.clone());
    return response;
  } catch (err) {
    return null;
  }
}

self.addEventListener('fetch', event => {
  const request = event.request;
  if (request.method !== 'GET' || new URL(request.url).origin !== self.location.origin) return;

  event.respondWith((async () => {
    const cache = await caches.open(CACHE_NAME);
    const cached = await cache.match(request, { ignoreSearch: true });
    const network = fetchFromNetwork(request, cache).then(response => response || cached);

    if (!cached) {
      const response = await network;
      if (response) return response;
      // 完全离线且这个地址从没缓存过：页面导航退回到已缓存的页面文件，其它请求照常失败
      if (request.mode === 'navigate') return (await caches.match('./salary.html')) || Response.error();
      return Response.error();
    }

    // 网络快就用网络的；超过限时先回缓存，网络请求继续在后台完成并更新缓存
    const timeout = new Promise(resolve => setTimeout(() => resolve(cached), NETWORK_TIMEOUT_MS));
    return Promise.race([network, timeout]);
  })());
});
