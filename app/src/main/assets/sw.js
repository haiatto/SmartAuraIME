// 以前の試験で入れた「ページの保存」を片付けるためだけのもの。
// 保存済みの端末がこれを受け取ると、保存した版を消して自分も外れる
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', e => e.waitUntil((async () => {
  for (const k of await caches.keys()) await caches.delete(k);
  await self.registration.unregister();
})()));
