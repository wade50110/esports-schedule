# Discord 賽程通知 設計（2026-12-05）

## 目的
除了網頁推播，再把賽程提醒發到一個 Discord 頻道並 tag 指定的人，讓他們不用開網頁也知道今天有沒有比賽、幾點開打。

## 要做到
- 每天台灣時間 00:00 和 12:00 各發一則「當天 00:00～23:59 的比賽」彙整；當天沒比賽就不發。
- 每場比賽開打前一小時再發一則（跟現有網頁推播同一時機，比賽改期也一樣會再發）。
- 系統第一次上線（設定好 Discord 後的第一次同步）馬上發一則「賽程通知已啟動」加當天賽程，當天沒比賽也發。（2026-12-05 追加）
- 每則都 tag 同一批人。

## 不做
- 不用 bot、不私訊、不依隊伍分開 tag。
- 網頁推播的行為不變。

## 做法
| 做法 | 取捨 |
|---|---|
| **每日彙整跟著 10 分鐘同步一起跑（選定）** | GitHub 漏跑一次，下一輪會補上；要多一張表記錄發過的時段 |
| 另開每天跑兩次的排程 | 程式較單純；但整點負載高時 GitHub 可能直接丟掉那次排程 |
| **用 Webhook 發訊息（選定）** | 在頻道裡 tag 人就夠了 |
| 用 bot 發訊息 | 要多管一組 token 和權限，這裡用不到 |

## 設計

**設定**：`.env` 和 GitHub Secrets 加兩個值：
- `DISCORD_WEBHOOK_URL`：頻道的 Webhook 網址（機密）。
- `DISCORD_MENTION_IDS`：要 tag 的 Discord 使用者 ID，用逗號分隔。
- `DISCORD_ROLE_IDS`：要 tag 的身分組 ID，用逗號分隔（2026-12-05 追加：使用者實際要 tag 的是一個身分組）。

沒設 `DISCORD_WEBHOOK_URL` 時 Discord 部分整個略過，網頁推播照常運作。

**Supabase**（更新 `schema.sql`，另外附一段升級用的 SQL，讓現有資料庫在 SQL Editor 跑一次）：
- `due_notifications()`：原本每個「比賽 × 推播訂閱者」回一行；改成每場到期的比賽再多回一行 `match TAB 時間 TAB 標題 TAB 聯賽 TAB 直播網址`。這樣沒有人訂閱網頁推播時，Discord 也照樣收得到。舊版 Java 遇到這種行會當成壞掉的訂閱略過，所以先改 SQL 或先推程式都不會出事。
- 新表 `digest_slots`：記錄已經發過的 00:00／12:00 時段。
- 新函式 `due_digest()`：算出最近一個 00:00 或 12:00 時段（台灣時間）。如果這個時段還沒發過，而且離時段開始不到 3 小時，就把時段記下來，並回傳當天的比賽（時間、狀態、標題、聯賽）；否則回傳空。3 小時的限制是為了避免延遲太久的執行發出過時的彙整；唯一的例外是第一次（`digest_slots` 還是空的），會不管時間直接發，回傳內容第一行是 `first`。

**Sync.java**：每次執行依序做「同步賽程 → 網頁推播與 Discord 開賽提醒 → 每日彙整」。
- 新增 `java backend/Sync.java discordtest`：發一則測試訊息，確認 Webhook 和 tag 都正常。
- 用 Discord 的 `allowed_mentions` 只允許 tag 設定的那幾個人和身分組；比賽標題裡就算出現 `@everyone` 也不會誤 tag 所有人。
- Discord 發送失敗只記 log，不影響網頁推播。錯誤訊息不印出 Webhook 網址，因為 repo 是公開的，Actions log 所有人都看得到。

**訊息樣子**（`@小明` 是實際 tag 的位置）：
```
@小明 @小華
📅 今天 12/06（週日）的比賽
`10:00` Team Spirit vs NAVI · IEM Katowice（已結束）
`17:00` T1 vs GEN · LCK
```
```
@小明 @小華
🔔 T1 vs GEN 17:00 開打 · LCK
<直播網址>
```

## 要知道的事
- 送達時間：整點或開賽前一小時之後，0～20 分鐘內送到（GitHub 排程延遲）。
- Discord 發送失敗不會重試，那一則就漏了；網頁推播現在也是這樣。
- 半夜 00:00 那則也會 tag，被 tag 的人手機會響，除非把頻道設成靜音。

## 留給實作決定
- 訊息的細部用字和排版。
- 測試方式：沿用 `selftest`，加上訊息格式與 JSON 跳脫的檢查。

## 上線時你要做的事
1. 在 Discord 頻道建立 Webhook，複製網址。
2. 開啟 Discord 開發者模式，複製要 tag 的人的使用者 ID。
3. 在 Supabase SQL Editor 跑升級用的 SQL（要在設定 GitHub Secrets 之前）。
4. 把兩個值填進 `.env`，執行 `gh secret set -f .env`。
5. 執行 `java backend/Sync.java discordtest` 確認收得到。
