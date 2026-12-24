// このページを端末に保存しておき、Aura に届かないとき（Wi-Fi が無いなど）は保存した版を出す。
// 保存するのはページ（/）だけ。ほかの通信（/routes, /ws など）には手を出さない
const CACHE = 'page-v1';

self.addEventListener('install', e => {
  e.waitUntil(caches.open(CACHE).then(c => c.add(new Request('/', { cache: 'no-store' }))).then(() => self.skipWaiting()));
});
self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));

self.addEventListener('fetch', e => {
  const r = e.request, u = new URL(r.url);
  if (r.method !== 'GET' || u.origin !== location.origin || (u.pathname !== '/' && u.pathname !== '/index.html')) return;
  e.respondWith((async () => {
    const c = await caches.open(CACHE);
    try {
      const ctl = new AbortController(), t = setTimeout(() => ctl.abort(), 2500);
      const res = await fetch('/', { cache: 'no-store', signal: ctl.signal });
      clearTimeout(t);
      if (res.ok) await c.put('/', res.clone());
      return res;
    } catch (err) {
      const hit = await c.match('/');
      if (!hit) throw err;
      // 保存した版だと分かるように印を付ける
      const html = (await hit.text()).replace('<head>', '<head><meta name="from-save">');
      return new Response(html, { headers: { 'Content-Type': 'text/html; charset=utf-8' } });
    }
  })());
});
