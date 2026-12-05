const { SUPABASE_URL, SUPABASE_KEY, VAPID_PUBLIC_KEY } = window.CONFIG;
// Legacy anon keys are JWTs and also go in Authorization; the newer sb_publishable_ keys are not JWTs.
const headers = { apikey: SUPABASE_KEY, ...(SUPABASE_KEY.startsWith('eyJ') && { Authorization: `Bearer ${SUPABASE_KEY}` }) };
const COLORS = { T1: '#e2012d', 'Team Spirit': '#1a9e55' };
const msg = text => { document.getElementById('msg').textContent = text; };

const calendar = new FullCalendar.Calendar(document.getElementById('calendar'), {
  locale: 'zh-tw',
  initialView: matchMedia('(max-width: 600px)').matches ? 'listMonth' : 'dayGridMonth',
  headerToolbar: { left: 'prev,next today', center: 'title', right: 'dayGridMonth,listMonth' },
  height: 'auto', // grow with the content: no inner scrollbar hiding matches, and wrapped names get room

  eventTimeFormat: { hour: '2-digit', minute: '2-digit', hour12: false },
  // shortcut: Supabase returns at most 1000 rows, so newest first keeps upcoming matches; add a begin_at range filter if old history matters.
  events: async () => {
    const res = await fetch(`${SUPABASE_URL}/rest/v1/matches?select=*&order=begin_at.desc`, { headers });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    return (await res.json()).map(m => ({
      title: m.status === 'canceled' ? `（取消）${m.title}` : m.title,
      start: m.begin_at,
      ...(m.stream_url && { url: m.stream_url }), // a present-but-empty url becomes the string "null"/"undefined"
      color: COLORS[m.team],
      extendedProps: { league: m.league },
    }));
  },
  eventSourceFailure: e => msg(`讀取賽程失敗：${e.message}（請確認 config.js 的 Supabase 設定）`),
  eventDidMount: ({ event, el }) => { el.title = event.extendedProps.league ?? ''; },
  eventClick: ({ event, jsEvent }) => {
    jsEvent.preventDefault();
    if (event.url) open(event.url, '_blank', 'noopener');
  },
});
calendar.render();

const button = document.getElementById('notify');
if (!('serviceWorker' in navigator) || !('PushManager' in window)) {
  button.hidden = true;
  msg('這個瀏覽器不支援推播通知。iPhone 請用 Safari 的「加入主畫面」，再從主畫面打開這個網站。');
} else {
  const registration = navigator.serviceWorker.register('sw.js');
  button.onclick = async () => {
    try {
      if (await Notification.requestPermission() !== 'granted') return msg('通知權限被拒絕了，請到瀏覽器的網站設定裡允許通知。');
      const key = Uint8Array.from(atob(VAPID_PUBLIC_KEY.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
      const sub = (await (await registration).pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: key })).toJSON();
      const res = await fetch(`${SUPABASE_URL}/rest/v1/push_subscriptions`, {
        method: 'POST',
        headers: { ...headers, 'Content-Type': 'application/json', Prefer: 'return=minimal' },
        body: JSON.stringify({ endpoint: sub.endpoint, p256dh: sub.keys.p256dh, auth: sub.keys.auth }),
      });
      if (!res.ok && res.status !== 409) throw new Error(`儲存通知設定失敗（${res.status}）`); // 409: already subscribed
      msg('通知已開啟：比賽開打前一小時內，這台裝置會收到通知。');
    } catch (e) {
      msg(`開啟通知失敗：${e.message}`);
    }
  };
}
