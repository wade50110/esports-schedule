# T1 × Team Spirit 賽程通知日曆

把 T1（LoL）和 Team Spirit（CS2）的公開賽程放進一個網頁日曆，開賽前一小時內用瀏覽器推播通知你。

```
PandaScore API ──> backend/Sync.java（GitHub Actions 每 10 分鐘跑一次）──> Supabase
                                     └─ 快開賽的比賽 ──> Web Push ──> 你的手機或電腦
docs/（GitHub Pages）──讀賽程、存推播訂閱──> Supabase
```

| 位置 | 內容 |
|---|---|
| `backend/Sync.java` | 同步賽程、發送推播。只用 JDK 21，不需要 Maven：`java backend/Sync.java` |
| `supabase/schema.sql` | 資料表、權限，以及後端呼叫的兩個函式 |
| `docs/` | 網頁本體（FullCalendar），由 GitHub Pages 直接提供 |
| `.github/workflows/sync.yml` | 每 10 分鐘執行一次同步 |

## 設定步驟

### 1. Supabase
1. 到 [supabase.com](https://supabase.com) 建一個專案。
2. 打開 **SQL Editor**，貼上 `supabase/schema.sql` 的全部內容後按 **Run**。
3. 到 **Project Settings → API**，記下三個值：
   - Project URL
   - `anon` 或 `publishable` key（公開用，會放在網頁上）
   - `service_role` 或 `secret` key（**機密**，只放在 GitHub Secrets）

### 2. PandaScore
到 [pandascore.co](https://pandascore.co) 註冊免費帳號，取得 API token。免費方案每小時可呼叫 1000 次，這個專案每小時大約只用 12 次。

### 3. 填設定
- `docs/config.js`：填入 `SUPABASE_URL` 和 anon/publishable key。這兩個值本來就會公開，可以 commit。
- `.env`（已被 gitignore，不會上傳）：填入 `PANDASCORE_TOKEN`、`SUPABASE_URL`、`SUPABASE_SERVICE_KEY`。VAPID 金鑰已經產生好放在裡面了。

### 4. GitHub
repo 要設成**公開**：免費帳號只有公開 repo 能用 GitHub Pages，而且公開 repo 的 Actions 執行時間不限。
```powershell
gh secret set -f .env
```
這會把 `.env` 裡的值全部存成 repo 的 Secrets。接著：
- **Settings → Pages**：Source 選 **Deploy from a branch**，分支選 `main`、資料夾選 `/docs`。
- **Actions → sync → Run workflow**：手動跑一次，確認 log 裡每隊都有抓到比賽。

## 在本機執行
```powershell
Get-Content .env | ForEach-Object { $k, $v = $_ -split '=', 2; Set-Item "env:$k" $v }
$env:VAPID_SUBJECT = 'https://github.com/<帳號>/<repo>'
java backend/Sync.java            # 同步並發送推播
java backend/Sync.java selftest   # 用 RFC 8291 的範例驗證推播加密
```

## 要知道的事
- **通知時間**：GitHub 的排程常會延遲幾分鐘到十幾分鐘才執行，所以通知會在開賽前 60 分鐘到開賽後 15 分鐘之間送到。比賽改期的話會再通知一次。
- **iPhone**：要先在 Safari 用「分享 → 加入主畫面」，再從主畫面打開網站並按「開啟開賽通知」，才收得到推播（需要 iOS 16.4 以上）。
- **排程停用**：repo 連續 60 天沒有任何 commit，GitHub 會自動停用排程；到 Actions 頁面重新啟用就好。
- **換隊伍**：修改 `backend/Sync.java` 裡的 `TEAMS`（PandaScore 的隊伍 slug），並同步更新 `docs/app.js` 裡 `COLORS` 對應的隊名。
- **重新產生 VAPID 金鑰**（`java backend/Sync.java keys`）：舊的推播訂閱會全部失效，每台裝置都要重新按一次「開啟開賽通知」。
