# T1 × Team Spirit 賽程通知日曆

把 T1（LoL）和 Team Spirit（CS2）的公開賽程放進一個網頁日曆，開賽前一小時內用瀏覽器推播通知你。也可以發到 Discord 頻道並 tag 指定的人：每天 00:00、12:00 發當天賽程，開賽前一小時再提醒一次。

```
PandaScore API ──> backend/Sync.java（GitHub Actions 每 10 分鐘跑一次）──> Supabase
                                     ├─ 快開賽的比賽 ──> Web Push ──> 你的手機或電腦
                                     └─ 快開賽的比賽、每日賽程 ──> Discord Webhook ──> 頻道
docs/（GitHub Pages）──讀賽程、存推播訂閱──> Supabase
```

| 位置 | 內容 |
|---|---|
| `backend/Sync.java` | 同步賽程、發送推播與 Discord 訊息。只用 JDK 21，不需要 Maven：`java backend/Sync.java` |
| `supabase/schema.sql` | 資料表、權限，以及後端呼叫的三個函式 |
| `supabase/upgrade-discord.sql` | 在加入 Discord 之前就建好的資料庫，跑這個檔補上 Discord 需要的部分 |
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

### 5. Discord（選用）
不設定的話只會有網頁推播。
1. **產生 `DISCORD_WEBHOOK_URL`**：在 Discord 對要收通知的頻道按齒輪「編輯頻道」→「整合」→「Webhook」→「新 Webhook」，取個名字（例如「賽程通知」），按「複製 Webhook 網址」。你要有該伺服器的「管理 Webhook」權限。這個網址等同密碼，拿到的人就能在頻道發訊息，不要貼到公開的地方。
2. **產生要 tag 的 ID**：先到「使用者設定」→「進階」打開「開發者模式」。使用者和身分組的 ID 都是 17～20 位數字，看起來一樣，所以要分開放；兩種可以同時用，也可以只用一種，多個 ID 用逗號隔開。
   - **身分組 → `DISCORD_ROLE_IDS`**：「伺服器設定」→「身分組」，在要 tag 的身分組上按右鍵（或按旁邊的「⋯」）→「複製身分組 ID」。如果訊息裡有出現身分組，但成員沒收到通知，到該身分組的「顯示」分頁打開「允許任何人 @提及此身分組」。
   - **個人 → `DISCORD_MENTION_IDS`**：在成員名單或訊息上對那個人按右鍵 →「複製使用者 ID」。被 tag 的人要能看到這個頻道。
3. 填進 `.env`：
   ```
   DISCORD_WEBHOOK_URL=https://discord.com/api/webhooks/...
   DISCORD_ROLE_IDS=345678901234567890
   DISCORD_MENTION_IDS=123456789012345678,234567890123456789
   ```
4. 如果資料庫是在加入 Discord 之前建的，到 Supabase **SQL Editor** 貼上 `supabase/upgrade-discord.sql` 的全部內容後按 **Run**。
5. 再跑一次 `gh secret set -f .env`，把新的值存進 GitHub Secrets。
6. 在本機跑 `java backend/Sync.java discordtest`（先依下一節載入 `.env`），頻道裡應該會出現一則 tag 了那些人或身分組的測試訊息，終端機會印出 tag 了幾個使用者、幾個身分組。

## 在本機執行
```powershell
Get-Content .env | ForEach-Object { $k, $v = $_ -split '=', 2; Set-Item "env:$k" $v }
$env:VAPID_SUBJECT = 'https://github.com/<帳號>/<repo>'
java backend/Sync.java              # 同步並發送推播與 Discord 訊息
java backend/Sync.java selftest     # 用 RFC 8291 的範例驗證推播加密，並檢查 Discord 訊息格式
java backend/Sync.java discordtest  # 發一則測試訊息到 Discord
```

## 要知道的事
- **通知時間**：GitHub 的排程常會延遲幾分鐘到十幾分鐘才執行，所以通知會在開賽前 60 分鐘到開賽後 15 分鐘之間送到。比賽改期的話會再通知一次。
- **Discord 每日賽程**：台灣時間 00:00、12:00 之後的第一次同步會發當天 00:00～23:59 的比賽，當天沒比賽就不發。已經過了 3 小時的時段不會補發。發送失敗不會重試。
- **Discord 啟動通知**：設定好 Discord 之後的第一次同步，會馬上發一則「賽程通知已啟動」加上當天賽程，當天沒比賽也會發。想再收一次的話，在 SQL Editor 執行 `delete from digest_slots;`。
- **iPhone**：要先在 Safari 用「分享 → 加入主畫面」，再從主畫面打開網站並按「開啟開賽通知」，才收得到推播（需要 iOS 16.4 以上）。
- **排程停用**：repo 連續 60 天沒有任何 commit，GitHub 會自動停用排程；到 Actions 頁面重新啟用就好。
- **換隊伍**：修改 `backend/Sync.java` 裡的 `TEAMS`（PandaScore 的隊伍 slug），並同步更新 `docs/app.js` 裡 `COLORS` 對應的隊名。
- **重新產生 VAPID 金鑰**（`java backend/Sync.java keys`）：舊的推播訂閱會全部失效，每台裝置都要重新按一次「開啟開賽通知」。
