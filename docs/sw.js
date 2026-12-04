// Payload comes from due_notifications() in supabase/schema.sql: { title, league, begin_at, url }.
self.addEventListener('push', event => {
  const m = event.data.json();
  const time = new Date(m.begin_at).toLocaleTimeString('zh-TW', { hour: '2-digit', minute: '2-digit', hour12: false });
  event.waitUntil(self.registration.showNotification(m.title, {
    body: [`${time} 開打`, m.league].filter(Boolean).join(' · '),
    data: m.url,
  }));
});

self.addEventListener('notificationclick', event => {
  event.notification.close();
  event.waitUntil(clients.openWindow(event.notification.data || './'));
});
