# CLAUDE.md — rmssd-h10n

Polar H10 からリアルタイムに **RMSSD（HRV）** を算出する Node.js ツール。Vibe Coding 中の自律神経モニタリング用途。

## クイックリファレンス

```bash
npm install                      # 依存導入（@abandonware/noble, express, ws）
node index.js                    # 常駐モニター（HR-RR、デフォルト、自動再接続）
node index.js --simulate         # ハードウェアなし（合成RR）
node index.js --ecg              # PMD生ECG経路（実験的・後述の理由で不安定）
node tools/measure.js -s 30      # ワンショット計測 → JSONをstdout（生成AI/スクリプト用）
node tools/vitals.js [--json]    # 常駐セッションの現在値を読む
node tools/scan.js               # 周辺BLEデバイス列挙（H10が見えるか確認）
```

- ダッシュボード: `http://localhost:3000`（`--port`変更可、監視運用は3010を使用）
- ステータスAPI: `/api/status`、ファイル: `data/status.json`（毎秒更新）

## アーキテクチャ

```
H10 ──BLE──┬─ (default) HRサービス0x2A37 → RR間隔
            └─ (--ecg)   PMD生ECG130Hz → R波検出(qrs.js)
                                          → rmssd.js(窓RMSSD) ─┬─ server.js (graph/WS/API)
                                                               ├─ csv.js   (data/*.csv)
                                                               └─ statusfile.js (status.json)
```

| ファイル | 役割 |
|---|---|
| `index.js` | CLI・1Hzレポートループ・モード分岐・**自動再接続**・graceful shutdown |
| `src/hrm.js` | HR Measurement(0x2A37) パーサ（HR + RR、RRは1/1024秒単位） |
| `src/pmd.js` | PMD UUID・ECG開始/停止コマンド・ECGフレームパーサ（`--ecg`用） |
| `src/qrs.js` | ストリーミングR波検出（簡略Pan-Tompkins、`--ecg`用） |
| `src/rmssd.js` | スライディング窓 RMSSD/SDNN/HR・**local-median+dRRアーティファクト除去**・RMSSDのEMA平滑値（`compute(nowMs)`でstale退避） |
| `src/analysis.js` | `Baseline`（安静ゲート付き中央値・JSON永続化）+ `StateClassifier`（lnRMSSD差分・HRデッドバンド・ヒステリシス）・覚醒度0-100 |
| `src/respiration.js` | RSA呼吸数推定（RR→4Hz補間→2次detrend→**Welch PSD**→探索帯0.10-0.50Hzのピーク）。confidenceは**SNR×ピーク鋭さ**の信号品質。`node src/respiration.js`で自己テスト |
| `src/ble.js` / `src/hr-session.js` | noble操作＋単一所有者の scan→connect→subscribe→cleanup→backoff。native遅延完了も世代外として解放 |
| `src/connection-status.js` / `src/sample-freshness.js` | 有界BLE診断イベント／受信・受理時刻を分けた測定鮮度ゲート |
| `src/server.js` | express静的 + WebSocket + `/api/status` + `POST /api/baseline/reset`（`events`で通知、close時にWSも閉じる） |
| `src/time.js` | `localIso()` = JSTオフセット付きISO（`+09:00`）。**全タイムスタンプはこれを使う** |
| `tools/measure.js` | ワンショット計測CLI。stdout=JSONのみ/stderr=ログ。watchdogで必ず終了 |
| `tools/vitals.js` | status.json or `/api/status` を読む（`--json`/`--watch`対応） |
| `tools/{scan,hrdump,ecgdump,shutdown-test}.js` | 診断用 |

## 重要な前提・ハマりどころ（このセッションで判明）

1. **PMD生ECGはWindows(WinRT)+nobleで不安定**。コントロールポイントのread/write/indicateが `communication status: 2`(ProtocolError) になりECG 0フレーム。**デフォルトのHR-RR経路を使うこと**。RMSSDにはRRで十分（R波検出はH10ファーム側＝高品質）。`--ecg`は実験用。
2. **H10のPMD/ECGは単一接続専用**。スマホのPolar Flow/Beatや他アプリが掴んでいるとHR/RRは取れてもECGは流れない。
3. **Windowsでペアリング不要**。nobleが直接GATT接続する。OS設定でペアリング/接続すると逆に干渉しうる。
4. **force-killは厳禁**。`Stop-Process -Force`等で強制終了するとWindowsがBLE接続を掴んだまま残り（orphaned）、H10が広告停止→次のスキャンで見つからない/`discoverHr`がハング。**正常停止はターミナルで Ctrl+C**（`disconnectAsync`が走る）。force-killしてしまったらH10をストラップから外す or Bluetooth OFF→ONで復帰。
5. **自動再接続あり**: HR-RR経路は単一の`HrSession`が再スキャン→再接続を所有する。discover/subscribe/scan停止/切断に期限があり、指数backoff＋jitter（上限60秒）で再試行する。期限後にnative connectが遅延成功しても、同じdevice IDを解放し終えるまで次のconnectを開始しない。
6. **タイムスタンプは全てJST**（`src/time.js`の`localIso()`）。`new Date().toISOString()`(UTC/Z)は使わない。
7. **scanはallowDuplicates=true必須**。H10は名前なし/Polar名つきの広告を交互に出すため、falseだと名前マッチに引っかからない（`src/ble.js`）。

## プロセス管理（Windows）

```bash
# 監視を常駐起動（run_in_background）
node index.js --port 3010

# 動いているか / ポート占有を確認
pwsh -NoProfile -Command "Get-NetTCPConnection -State Listen | Where-Object {$_.LocalPort -eq 3010} | Select LocalPort,OwningProcess"

# 停止（Ctrl+Cが使えない常駐は最終手段でStop-Process。orphan化に注意）
pwsh -NoProfile -Command "Get-NetTCPConnection -State Listen | Where-Object {$_.LocalPort -eq 3010} | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force }"
```

## コード規約

- CommonJS（`require`）。Node >= 18。
- 既存の簡潔なスタイルに合わせる。各モジュールは単一責務。
- 新しいタイムスタンプは必ず `localIso()`。BLE操作はハング前提でタイムアウト/フォールバックを付ける。
- `data/` は実行時出力（gitignore対象、`.gitkeep`のみ追跡）。

## 解析・ダッシュボード

- **baseline**: 接続後 約60サンプル(≈1分)で RMSSD(EMA平滑値)/HR の中央値を確定。**安静ゲート**で直近HR中央値から大きく外れる読み（装着直後/会話/動作の過渡）は採用しない。ダッシュボードの「**安静で基準を取り直す**」(`POST /api/baseline/reset`)で再キャリブ。確定baselineは`data/baseline.json`に保存、`--load-baseline`で24h以内のものを再利用。
- **状態(気分)**: `StateClassifier`が **lnRMSSD差分 + HRデッドバンド** で分類し、**45sのヒステリシス**でラベルのバタつきを抑制。区分: リラックス・回復 / 回復傾向 / 平常・安定 / 集中 / ストレス・緊張↑ / 高負荷・興奮。状態判定にはRMSSDの**EMA平滑値**を使う。**HRV推定であって診断ではない**。
- **呼吸数**: RSA + **Welch PSD**（60s窓50%オーバーラップ平均）。探索帯0.10–0.50Hz。confidenceは `peak/ノイズフロア(中央値)` のSNRとピーク鋭さの合成＝**信号品質**（確率ではない）。約30–60秒は`preview`（暫定）、60秒以上で正規。直近5推定の中央値で時間平滑。低RMSSD(弱RSA)では「正しく低品質」になり得る。
- **タイムライン目安**: 計測待ち解消 約1–2秒 / 呼吸数 暫定 約30秒・正規 約60秒 / baseline確定(状態表示) 約60秒。
- **長期トレンド**: ダッシュボード下部に **5分／15分／30分平均**のRMSSD/HR/呼吸グラフ（3段、共通 `makeTrend` ファクトリ）。各粒度は独立キーでlocalStorage永続化（`rmssd-h10n.trend5.v1`／`.trend.v1`(15分・back-compat)／`.trend30.v1`、最大4000/1500/800区間）し、日をまたいで蓄積。読込時は詳細履歴から過去バケットを再構築し、以降はライブ点を現在バケットに加算→各境界で確定。**穴埋め再計算の再取得窓 `WIDE`（`app.js`）は最広バケット幅=30分**（30分バケットを完全にカバーしないと部分集計で平均が壊れる）。
- **状態カラー帯**: WS `point` に `tone` を乗せ、Chart.jsプラグイン（`stateBandPlugin`）で両グラフ背景を状態色で塗る。トレンドはバケット最多トーン。過去データ（tone未記録）は `toneFromVitals()`（クライアント版classifyRaw）でRMSSD/HRから遡って再計算（現baseline適用・ヒステリシス無し）。`refreshBands()`はbaseline確定時に発火。
- **UI規約**: 絵文字は使わない（色インジケータ＋テキストで表現）。ダッシュボードの詳細履歴は **localStorage** に保存（`rmssd-h10n.history.v1`、最大約3600点）、「履歴をクリア」で詳細・長期トレンド両方を消去。

## Android アプリ（Capacitor）＋ H10オフライン穴埋め

`app/` が Capacitor アプリ。ネイティブ常駐で計測し、離席/圏外/アプリkill/端末再起動で BLE 切断中も **H10本体メモリの RR 記録**から復元して時間連続にする。**Androidはネイティブエンジン単一**（旧 in-WebView JS 計測エンジンと「計測エンジン」切替は撤去。JS Monitor は `?sim=1` の開発用シミュレーションのみ。`app.js` の `useNative = isAndroid`。`engine` kv の `js` は実質「停止」センチネルで、BootReceiverは `native` の時だけ再開）。

```
app/android/.../MonitorService.java   前面サービス（エンジン所有・START_STICKY・user-stop⇔OS-kill区別・TtsSpeaker所有・無反応時は通知文面を切替・再接続待機中だけCPU wakelockを放す）
                HrvEngine.java         1Hz計算ループの統括（RMSSD/姿勢/baseline/state＋stream watchdog）。録音/呼吸/読み上げ/JSON組立は各モジュールへ委譲
                PolarBle.java          Polar BLE SDK 6.16.1(Java/RxJava3) 駆動。短いlive-control lane＋直列PFTP lane、録音状態機械、自前再接続監督
                PolarBonding.java      OSボンディング（createBond＋bond状態待ち。PFTP=暗号化リンク必須のため）／前面判定
                PairingPrompt.java     ペア設定プロンプトの予算（前面＋画面ONのみ・10分に1回・単調時計。pairing hold/PFTP/rebondで共有）
                PresenceWatch.java     再接続待機中のH10在圏検知（アドレス一致のLOW_POWERスキャン＋電話が既に持つリンク／ACL_CONNECTED。初回で停止して1回だけ通知）
                HeldLinkAttach.java    電話が既に持つH10リンクをSDKが接続できる状態にする判定（純Java、#37、前提11）
                HeldLinkDiscovery.java サービス検出なしで「接続済み」になった接続で検出を実行し、失われた通知を登録し直す（純Java、#37/#40、前提11）
                PolarSdkSessions.java  上記2つと録音の読み出し準備を実SDKのセッションへ適用（BDBleApiImpl の listener などを reflection で取得）
                RecordReadPriority.java H10録音の読み出し中の接続優先度（最初の応答から上げ、終了時に戻す。純Java、#35）
                RecordReadWindow.java  録音の読み出し中は無反応の無音を数えない（読み出し後は終了時点から。純Java、#40、前提6）
                TransferMeter.java     H10録音の読み出しの進み具合ログ（パケット数・バイト数・待ち時間。純Java、#35）
                StallWatchdog.java     接続中なのにRRが来ない時の nudge／強制再接続の時間割（純Java、前提6）
                WakeupTimer.java       CPUスリープ中も実時間で進む遅延（executor＋allow-while-idleアラームの早い方を1回実行）
                RecordingBackfillStore.java  H10録音ライフサイクル(RecordingStore)＋穴埋め再生の永続化（narrow Db IF。失敗時はfalseで未取得スロットを守る）
                RespirationTracker.java RSA呼吸：受理NN窓＋throttled Welch再計算＋last-good保持（信頼度を経時減衰）
                RelaxReadout.java / TtsSpeaker.java  リラックス読み上げ文面生成 / ja-JP TTS（画面OFFでも前面サービスで継続）
                HrvTime.java / HrvJson.java  JSTタイムスタンプ / 点・status JSON組立（live/backfill共有=key drift防止）
                HrvDb.java             SQLite=真実の源。ユーザー別points_v3/status/集約＋recordings/backfill ledger/quarantine
                HrvNativePlugin.java   WebViewブリッジ（live push＋getPointsSince/getUnmergedImports catch-up＋baseline/posture/rrLog制御）
                BootReceiver.java      BOOT_COMPLETEDで監視を再開（kv engine==native時）
                hrv/Backfill.java      穴埋め純計算（fetchしたRR列をstart-anchor前進再生→秒境界の点列。JUnitゴールデン）
                hrv/{Rmssd,Analysis,Respiration,Posture,Steps,BodyState}.java  計算コア（JUnit対象）
                hrv/BathDetector.java  保存済み心拍からの入浴らしい時間の推定（#38、JUnit対象）
app/src/app.js + app/www/index.html    ダッシュボード（esbuild: src→www/app.js、index.htmlはwww直）
```

### ビルド／配信
- `cd app && npm run build`（esbuild: `src/app.js`→`www/app.js`）→ `npx cap copy android` → `cd app/android && ./gradlew :app:assembleDebug`。
- ユニット: `./gradlew :app:testDebugUnitTest`。コンパイルのみ: `:app:compileDebugJavaWithJavac`。
- WiFi越しadb: USB接続中に `adb tcpip 5555` → IP取得 → `adb connect <phone-ip>:5555`（USB抜いてもWiFi維持）。
- **Javaのみ（ネイティブ）変更**は `:app:assembleDebug` だけでよい（npm/cap copy不要）。**web（index.html/app.js）変更時のみ** `cd app && npm run build`＋`npx cap copy android`。
- `minSdk 26`（Polar SDK 要件で 24→26。Android 8.0未満を切る決定。実機 moto g05 は可）。
- 依存: `.npmrc` と `app/.npmrc` の `min-release-age=3` で、公開から3日未満の版を使わない。ロックファイルを更新したら `npm ci` を実行し、`node_modules` の版を確かめる（`npm install --package-lock-only` の後の `npm install` は「最新」と判断してファイルを入れ替えない。Gradle は `app/node_modules/@capacitor/android` を直接ビルドする）。

### Polar BLE SDK の前提（重要）
1. **`FEATURE_POLAR_DEVICE_TIME_SETUP` は有効化しない**。H10は時刻READ非対応で、SDKの feature-check probe が10sハング→**全ストリーム(HR含む)が落ちる**。穴埋めは自前クロックの start-anchor なのでデバイス時刻は不要。有効feature= HR / ONLINE_STREAMING / H10_EXERCISE_RECORDING / DEVICE_INFO / BATTERY_INFO（電池%は標準GATT 0x180F読み＝probeハング無し）。
2. **H10は録音PFTPにOSボンディング必須**（暗号化リンク）。ライブHR/ACCは通常ボンディング不要なので先に接続し、ボンディング待ちは専用PFTP workerで行う。stop中の待機完了がSDKを復活させないよう、SDK所有権は`LifecycleSlot`で閉じる。**例外: 電話側だけボンドを失ったH10は接続のたびに自分からペア要求を出し、同意されるまでRRが一切来ない**（#30）。Androidはその同意を「このアプリが`createBond`済み かつ 前面＋画面ON」の時だけダイアログで出し、それ以外は通知→30sでSMPタイムアウト→SDK自動再接続で約37s周期に再要求、のデッドロックになる。対策 `PolarBle.pairIfDue`（起動時・前面復帰時に、未ボンド＋RR途絶なら）: `restart("pairing",75s)`でリンクを保持→録音レーンで`ensureBonded`（進行中の要求の決着を待ってから`createBond`）→`reconnect`。moto g05(Android 15)実機では`createBond`自体はプロンプト無しでタイムアウトしたが、その後のH10要求が毎回アプリ上にダイアログで出た。status `pairingNeeded`＋通知文面`CollectionState.PAIRING`で利用者に知らせる。
3. **PFTP 106 (OPERATION_NOT_PERMITTED)**: 接続直後に録音操作を走らせるとストリーム確立と競合して106。対策=**接続後8秒ディレイ＋リトライ**、かつ **start前に必ずスロットを空ける**（stop→ours削除）。**録音中/非空スロットへ startRecording すると106**。
4. **ACCは `requestStreamSettings` で実機が出す組合せから選ぶ**（25Hz/16bit/2G優先）。ハードコードは拒否され姿勢が取れない。
5. **再接続/teardownは自前監督**＋force-kill厳禁。`am force-stop` を**スキャン中に繰り返す**とAndroid BLEスキャナがwedge→端末再起動で解消。接続中の単発force-stopは比較的安全。
6. **無反応リンクの段階的回復**（`StallWatchdog`、`HrvEngine` の1Hzティックから）: 「connected だが RR が来ない」が35秒を超えたら re-subscribe(nudge)（操作の間隔は45秒超）。70秒を超えても戻らなければ **強制クリーン再接続**（disconnect→connect）。最初の3回は同じ短い間隔、その後は直前の強制再接続から5分→10分→以降20分ごと（各最大25%遅らせる）で**打ち切らずに続ける**（#37。以前は3回で打ち切っていた）。RR復帰かユーザーの再接続で最初からやり直す。**H10の記録の読み出し中は無音を数えない**（`RecordReadWindow`、#40）: nudge・強制再接続・「無反応」の通知を出さず、読み出し後の無音は終了時点から数える。ユーザーの再接続は効く。切れた接続に残った読み出しは次の接続の監視を止めず、応答の止まった接続は SDK がパケット待ち90秒で読み出しを失敗にする。録音復元が PFTP 106 で詰まった時も **最大2回の強制再接続**で新しい bonded リンクを取り直す（`forceReconnectForRecording`）。それでも `adb install`/force-stop 後の H10本体側 wedge は phone 側からは確実には解けないことがある（物理的な再装着が確実、Bluetooth OFF→ONは間欠的）→前面通知を「**H10が無反応 — センサーを付け直してください**」に切替えて再装着を促す（`MonitorService.updateNotification`）。アプリ更新・終了のあとに繋がらなくなる原因の一つは前提11。
7. **接続ステージの所有者**（#28）: SDKの `deviceConnected/deviceDisconnected` は**メインスレッドへ非同期post**され、**自分で取り消した接続待ち（OPENING/OPEN_PARK）でも `deviceDisconnected` が来る**（6.16.1 バイトコードで確認）。そのため (a) リンク状態と接続系ステージは `BleConnectionRetry`（制御レーン `exec` 上）だけが持ち、`link_lost` は確立済みリンクの喪失時のみ。取り消しの反響は無視。(b) 明示的な張り直し（watchdog `stall`／録音 `recording_stuck`／`rebond`）は `markLinkDown()`＋`connectionRetry.restart()` で、**コールバック到着を待たず**自前の settle タイマーで再接続する。(c) ステージ公開は `BleStageReporter` に直列化：録音レーンは `recordingStage(gen, …)`（現行の接続世代だけ公開）、選択スキャンは覆い（終了時に下の状態へ戻す）、`stop` 後は全て破棄。`sink.onStage` を直接呼ばないこと。キャンセル失敗は `needs_action/connect_cancel_failed` で停止し、SDK接続成功かBluetooth OFF→ON（`adapterRestarted`）で再開。
8. **`connectToDevice` は閉じたセッションにしか効かない**（6.16.1 javap: セッションが null／`SESSION_CLOSED` 以外なら無言で無視。Bluetooth OFF は開いたセッションを OPEN_PARK に落とす）。そのため `reconnect`（rebond 後）と `adapterRestarted`（BT ON）は**先に `cancel()`（`disconnectFromDevice`）してから** `request` する。制御レーンに届いた `connected()` が既に `markLinkDown` 済みのリンクを指すなら**古い報告として無視し、監督の直前ステージを出し直す**（録音レーンがその短命リンクで `streaming` を出していても上書きする）。`request` 時点で SDK が既に接続済みなら、その場で `connected()` として引き取る。
9. **接続状態の検証は3段**（`app/src/test/.../Ble*`、追加依存なし）: (a) ステートフルPBT `BleConnectionRetryStatefulTest`／`BleStageReporterStatefulTest`（`StatefulPbt` の固定シード＋縮小。参照モデルと毎ステップ比較）、(b) 明示状態モデル検査 `BleLinkModelCheckTest`（PolarBle のメイン/制御/録音レーン・SDKセッションを模した BFS で全インターリーブを探索し、安全性＋協調回復を検査。既定深さ11≈390万状態/30秒（ペア設定 PAIR・backoff の待機と在圏検知 SIGHTED を含む。訪問状態をメモリに持つのでテストJVMは既定3GB）。深くするなら `./gradlew :app:testDebugUnitTest --tests '*BleLinkModelCheckTest' -Dble.mc.depth=13`（指定時だけテストJVMを12GB・テスト上限20分に、≈2,102万状態/200秒）。重複判定キーは後の挙動を変えうる全フィールドを含めること）、(c) ミューテーション `cd app/android && python tools/ble_mutation.py`（`BleConnectionRetry`/`BleStageReporter`/`PairingPrompt` を1箇所ずつ変異→上記テストで殺せるか、`--jobs 3` で約100秒。生存変異は新テストで殺すか等価と判断して記録。現状 216/219 殺し（`PairingPrompt` は17/17）、既知の等価変異3件＝`cancelTimer = null`／`beneath = null`（参照解放のみ）・stop 段の `overlay=false`（stop 後は何も公開しない））。`PolarBle` のレーン配線を変えたら `BleLinkModelCheckTest.Sys` も同じ形に直すこと。
10. **再接続待機（backoff）中は待機状態＝在圏検知＋CPUスリープ**（#31/#32）: 60秒の接続窓が失敗すると、SDKセッションを取り消して30→60→120→240秒(+≤25%)待つ。この間は何も保留していないので、監督は `BACKOFF` に入り `Link.standby(watch)` を呼ぶ: `PresenceWatch` がH10のアドレスで LOW_POWER スキャンし、`MonitorService` が常時保持の `rmssd:monitor` wakelock を放す（実測で端末消費の約98%がこのwakelockだった）。H10が見えたら `sighted()` で**待機を打ち切って即接続**（離席→戻った時に最大約5分待たされた #31 の原因）。backoff を抜ける全経路は最初に `resume()`（スキャン停止＋wakelock再取得）。待機タイマーだけ `WakeupTimer`（`ScheduledExecutor` は単調時計でサスペンド中に止まるため、`setAndAllowWhileIdle` アラームで起こす。Doze中は数分遅れうるが在圏検知が補う）。見えたのに繋がらなかった試行の直後の backoff は在圏検知しない（見えるが繋がらないH10で接続窓が連続しない）。停止済みエンジンの遅延報告で新エンジンのwakelockを外さないよう `cpuOwner` で照合する。接続中はwakelockを保持したまま（1Hzティックのイベント駆動化は未着手）。
11. **電話が既に持つH10リンクはSDKだけでは接続できない**（#37）: 接続中のH10は広告を出さない。アプリの更新や強制終了でこのアプリのプロセスが消えても、同じH10を使う別のGATTクライアント（AndroidのBatteryServiceプロファイルや他の健康アプリ）がリンクを保つことがある。6.16.1 の `connectToDevice` はセッションが無ければ広告を待ち続け、一度使ったセッションも切断後は non-connectable になる（原因は実機で確認）。対策: 接続の直前に `getConnectedDevices(GATT)` で対象アドレスがOS上で接続中なら、`HeldLinkAttach.prepare` が `PolarSdkSessions`（`BDBleApiImpl` の private `listener` を reflection で取得し `sessionByAddress`）経由で、閉じたセッションに ①OSが持つデバイス名から `processName` で機種名を設定し ②Heart Rate の16bit serviceを広告内容に足して接続可能にする。**機種名が空だと `isRecordingSupported` が false になり、H10本体の録音（穴埋め）が黙って無効になる**（能力表はAARの `assets/polar_device_capabilities.json`、既定は false。`search(true)` で作ったセッションも機種名が空）。セッションが無く名前が `Polar <機種> <ID>` の形でなければ作らない。閉じていないセッションには触れない。失敗しても通常の接続はそのまま行う。`PresenceWatch` は電話が既にリンクを持つ場合と、監視中の `ACL_CONNECTED`（`RECEIVER_EXPORTED`、1.5秒後）も在圏として扱う。**接続できても、SDKはサービス検出をせずに「接続済み」にする**: 電話がリンクを持っていると、アプリのGATTクライアントが付いた直後にAndroidがMTUを通知し、6.16.1 はそれを接続手順の終わりとみなしてサービス検出を省く（`PolarSdkContractTest` がSDKの接続状態機械で再現。実機でも「connecting」の約30ms後に「connected」になった）。この状態ではRR・電池残量・H10録音が何も流れず、`startHrStreaming` はサービスを10秒待って失敗する。`HeldLinkDiscovery` が毎回の接続で1秒後にHRサービスが検出済みかを確かめ、未検出ならSDK自身のサービス検出（`BDDeviceListenerImpl.connectionInterface` を reflection で取得）を実行し、検出で積まれたGATT操作を開始する（SDKの開始処理は空のキューに先に走ってしまうため）。通常の接続では何もしない。検出の途中でSDKが送った操作とキューの作り直しが重なると、先に送った操作の完了が未送信の新しい先頭を取り除き、通知の有効化が1つ失われる（電池残量など）。そこで検出の後、キューが空の状態を2回続けて見たら（最大30秒待つ。SDKは完了した書き込みをキューから外した後で状態を記録する）、SDKが自動で有効にするはずで状態が初期値 -1 のままの通知を1回だけ登録し直す（#40。失敗や無効化した通知はやり直さない。ログ `re-enabled notifications the late discovery missed: N`。実機ではアプリ更新の直後にこの確認が動き、抜けは0件だった（2026-11-29）。抜けた通知を実際に登録し直す場面は、実機では未確認）。**「connected」だけで成功と判断せず、RRと電池残量が届くことを確認する**。**SDKを更新するときは `PolarSdkContractTest` を通し、能力表を確認する**。実機（moto g05、Android 15）では、アプリ更新後に電話が持つリンクからの再接続が5回続けて成功し、接続の約2秒後にサービスを検出して、電池残量とRRが届いた（2026-11-29）。

### オフライン穴埋め（再起動を跨ぐ復元）
- H10本体= **単一スロット**。RR記録で **約95,000拍 ≒ 約20時間**、満杯で自動停止（上書きせず）。BLE切断中も記録継続。`PolarExerciseEntry.date`は信用不可(issue#168)→**自前クロックの start-anchor**で逆算せず前進再生。
- **録音状態機械**（`recordings`テーブルに永続化）: `starting`→`active` / `active_uncertain`→`fetching`→`persisted`→`removed` / `discarded_by_user`。**メタがDBに残るのでアプリ/OS再起動を跨いで復元**（在メモリだけに持たない）。`startRecording` 発行**前**に `starting`＋start-anchor を commit。
- **接続時フロー**: まず`requestRecordingStatus`でinactive/ours/foreign/unknownを分類し、unknown/foreignではstop/start/removeしない。`getOpenRecording`(DB) → 一致する on-device exercise を **exId↔identifier** で照合 → stop → fetch → `Backfill.replay`(start-anchor前進再生) → **`backfillCommit`（1トランザクションで `INSERT OR IGNORE` points ＋ `backfill_imports` ledger）** → 永続確認後に remove → 新規 start。**fetch/list失敗時は新規 startしない**。ローカル保存失敗はBluetooth再接続・rebondへ昇格せず、記録を保持して`needs_action/storage_unavailable`で終了する。
- **開始時刻の確定性**: `startRecording`の各再試行は新しいexId＋start-anchorを持つ。応答timeoutは同じexIdのactive状態と照合し、開始時刻を証明できない`starting`/`active_uncertain`のRRは時刻付きpointsへ変換せず`recording_quarantine`へ保存する。
- **接続先選択**: Androidは設定の「接続先H10」から明示選択し、`deviceMac`を通常起動・ユーザー切替・START_STICKY復元で共用する。未選択なら自動接続せず`device_selection_required`。Nodeは`--device <ID>`で保存、`--forget-device`で解除する。
- **接続診断**: statusの`connection`にstage/reason/attempt/nextRetryAtを含め、Android/Nodeとも直近64イベントだけを識別子・生RRなしで出力する。Androidは設定の「接続診断を書き出す」、Nodeは`GET /api/diagnostics`。
- **dedup/冪等**: 既存秒は `pointTimesIn` でスキップ＋`INSERT OR IGNORE`（liveの境界秒をnull姿勢で壊さない）。同一anchorは同一秒を再構築するので remove失敗→再取得しても二重化しない。
- **user-stop ⇔ OS-kill**: 明示停止(`stopEngine`)は `markUserStopped()`→`discarded_by_user`で**復元しない**。OS-kill(`onDestroy`でengine!=null)は `active`のまま→次回起動で復元。
- **UIへの反映はイベント非依存**: `backfill_imports` ledger を起動/復帰/イベントで drain（`getUnmergedImports`→`nativeBackfillMerge`→`__mergeBackfill`＝history再構築＋trend `replaceBuckets`）。WebView未アタッチ中のサービス単独復元も次回ロードで反映。「**離席分を復元しました（約N分・一部欠落）**」。
- **満杯(truncated)**: 録音が今より大きく前に自動停止＋RR上限/~18h で検知→復元範囲を `[start,start+duration]` に限定し `truncated` をledger/UIに明示。
- DBは **schema v3**。新規点・status・backfill ledgerはユーザー別テーブルへ保存し、5/15/30分集約もネイティブで更新する。旧v2のユーザー不明`points`は`legacy_unassigned`として削除せず保持する。`onUpgrade` は**追加のみ（旧pointsを消さない）**。
- H10 exerciseは、point＋ledgerのcommit、既commit確認、または生RRの`recording_quarantine`保存が成功した場合だけ削除可能。保存せずに削除してよいのは次の2つだけ: 利用者の明示停止で`discarded_by_user`にした同一exIdと、利用者が確認して「保存せずに削除」した記録（下の項目）。不正anchor、空replay、commit失敗を「何もなかった」として削除しない。追跡メタのない記録は自動では削除しない。
- **追跡メタのない記録の手動解放（#35）**: 「退避してH10を空ける」は利用者の確認後だけ、`HeldRecordingRelease` が状態確認→（記録中なら）停止→一覧→読み出し→生RRを`recording_quarantine`へ保存→削除の順で実行し、保存できなければ削除しない。失敗は手順ごとの理由（`release_status_failed`／`release_stop_failed`／`release_list_failed`／`release_fetch_failed`／`release_remove_failed`／`release_storage_failed`、想定外は`release_device_failed`）で画面と接続診断に出し、同じ記録をもう一度提示する。失敗の例外はネイティブログ`release ... failed:`に出るが、Capacitorの毎秒のstatusログで数分で押し流されるので、再現時はその場で取得する。実機の1件は、状態確認と一覧は成功するのに、読み出しを H10 が `OPERATION_NOT_PERMITTED(106)` で拒否した（H10 側が切断した後の接続でも同じ。原因は未特定）。**保存せずに削除（#35）**: 読み出しに失敗した（`release_fetch_failed`）提示に限り、同じ接続の間だけ「保存せずに削除」を出す（`HeldRecordingRelease.Offer.after`／`offersDiscard`、status `discardableRecording`）。確認後に `HeldRecordingRelease.discard` が、解放と同じ照合（自アプリの記録・確認した記録・現在の接続）と停止→一覧を行い、読み出しも保存もせずに削除する。削除を確認できなければ `discard_remove_failed` として提示し直し、削除できたらスロットを見直して、空なら新しい記録を始める。PC共有画面からは削除できない。実機では、読み出しを拒否された記録をこの手順で削除して新しい記録が始まり、続くアプリ更新後の穴埋めで新しい記録の読み出し（3パケット、512 bytes）に成功した（moto g05、2026-11-29）。
- **H10の記録の読み出し（#35）**: 自動の穴埋めも手動解放も `PolarBle.readRecord` を通る。SDK は次の PS-FTP パケットが90秒（`PROTOCOL_TIMEOUT_SECONDS`、`PolarSdkContractTest` で固定）届かなければ失敗にし、アプリは全体を15分で打ち切る（以前の60秒では、実機の12KBの読み出しが終わらなかった）。接続の優先度は H10 の最初の応答が届いてから上げ、終了時に戻す（`RecordReadPriority`。要求を出す瞬間の通信条件は変えない）。`TransferMeter` がパケット数・バイト数・待ち時間をログに出すので、応答なし・遅い・拒否を区別できる。読み出し中は無反応の監視を止める（前提6）。
- WebView catch-upは最新900点を先に描画し、固定上限付きkeyset page（最大2000点）で追従する。live受信時刻はdurable cursorを進めず、backfill importは範囲取得・解析・マージ成功後だけackする。localStorageは破棄可能な表示キャッシュで、長期集約の正本はSQLite。

### ネイティブ計算・UIの差分（Polar SDK移行後）
- **呼吸(native)は `src/respiration.js` から意図的に乖離**（`Respiration.java`＋`RespirationTracker.java`）: グローバル最大ではなく **局所最大ピーク** を採り、帯端 ~0.10Hz の Mayer波(baroreflex)を構造的に除外。低速帯0.10–0.15Hzは **SNR≥4＋鋭さ**を満たす時のみ採用し信頼度≤0.5で報告。1回のSNRディップで消さず **last-good を120s掛けて信頼度減衰**（Schäfer&Kratky 2008: RSAレートは1–2分平均）。HF帯 MIN_SNR=2.0。**Android唯一の計算経路なのでNode版と乖離してよい**。
- **画面OFF読み上げ(TTS)**: `TtsSpeaker`(ja-JP)＋`RelaxReadout` が 心拍/呼吸/RMSSD/基準比/状態 を **OFF/60s/30s** 周期で読み上げ（前面サービスで画面OFFでも継続、transient-duckフォーカス）。`connected`かつRRフレッシュでゲート。`HrvNativePlugin.setRelaxVoice(sec)`。
- **姿勢の前後判別**: `Posture.leanDir()` が **仰臥位リファレンス**(supine, ⊥upright)への射影で前傾/もたれを区別（+で背側=もたれ、−で胸側=前傾。supine未設定時はnull→角度ビンにフォールバック）。手動「姿勢の基準を取り直す」も **安静ゲート**（動作中は拒否し再試行を促す）。
- **メトリクス別フィルタ**: グラフ上に RMSSD/心拍/呼吸/姿勢/歩数 の表示トグル（既定全ON、localStorage永続、詳細/5分/15分すべてに反映）。
- **復帰時の再描画/早送り回避**: 一部端末(moto g05)で画面OFF復帰後にstaleフレーム→`__forceRepaint`(body display toggle)を visibilitychange/focus/pageshow＋`MainActivity.onResume`で発火。status/グラフ描画は rAF で coalesce（最新優先＝バックログの早送り表示を回避）。catch-upは最新スナップショットを先に適用→1回のbulk insert。

### 電池・電力・期間表示（機能）
- **H10電池残量**: Polar SDK `batteryLevelReceived`（接続時＋変化時／`FEATURE_BATTERY_INFO`）→ Sink `onBattery` → status `battery` → 接続バッジ隣に「電池 NN%」（≤20%黄/≤10%赤、切断中も last-known 保持）。Node CLI は標準 Battery Service `0x180F`/`0x2A19` を接続時 read（`src/ble.js discoverBattery`）。
- **レイアウト（#33）**: 画面形状ごとの上書きは `app/www/layout-portrait.css`（縦）／`layout-landscape.css`（横かつ高さ≤600px＝スマホ横持ち：左に数値・右にグラフの2列）／`layout-wide.css`（横かつ幅≥1024px・高さ≥601px＝PC共有サーバーをPCブラウザで見る時：上段に状態＋数値・下に全幅グラフ）。クエリは互いに排他。横と広い画面は `.wrap` の直下の子を `:nth-child` で配置するので、`.wrap` 直下に要素を足したら両ファイルの配置も直すこと。確認は `.claude/launch.json` の `app-www`（`python -m http.server 8091`）で `/?sim=1` を開く。
- **ユーザー再接続（#33）**: RRが20秒届かないと画面上部に「H10を再接続」バナー（`.wrap` の外）、設定メニューにも常設、前面通知には WAITING/WARMING/STALLED の時だけ「再接続」ボタン。`HrvNativePlugin.reconnect`→`HrvEngine.requestReconnect`（15秒クールダウン、`StallWatchdog` を最初の段階に戻す）→`PolarBle.userReconnect`＝`cleanReconnect("user", false)`。`adb install` 後の無反応H10（前提6）はこれで付け直さずに回復した（実機）。画面が接続なしを3分以上見続けると、バナーの文に「装着中なのに続くときは、BluetoothをOFF→ONしてください」を添える（#40。端末の BLE スキャンが何も受信しなくなり、OFF→ON で戻った実機の事例がある）。
- **全画面表示**: `MainActivity.hideStatusBar()` が `WindowInsetsControllerCompat` で**上のステータスバーのみ** immersive 非表示（ナビバーは残置／スワイプで一時表示）。`onCreate`＋`onWindowFocusChanged` で再適用。
- **入浴らしい時間の推定（#38）**: `hrv/BathDetector` は保存済みの点から1分ごとの中央値を作り、直前30分の中央値（安静時、観測10分以上）より12bpm以上高い状態が3分続いたら候補にする。**ゆっくり上がり**（最初の3分で上昇幅の60%未満・頂点まで5分以上・上昇20bpm以上）、**急に下がって**終わる（上昇幅の半分を失い、頂点以降に2分で15bpm以上の低下があり、次の1分も低いまま）8〜60分の区間だけを返す。10分を超える欠損を含むもの、加速度データが半分以上あって歩行・活動が3割以上か毎分20歩以上のものは除く。加速度が無ければ似た形の運動とは区別できない。短い接続の途切れは数えて表示する。閾値は初期値で精度は未検証。テストは合成データのみで、**実測値はリポジトリに入れない**。表示は `HrvNativePlugin.getBathEpisodes`（直近24時間）→ ストレスレポートと同じ `.reports` セル内の「入浴らしい時間（推定）」（`.wrap` の直下の子は増やさない）。起動・5分ごと・画面復帰・catch-up/穴埋めの反映後・ユーザー切替で取り直す（同時に1件、失敗時は前の表示を残す）。PC共有画面と `?sim=1` では非表示。
- **RMSSDロバスト窓化**（`Rmssd.java`＋`src/rmssd.js`、数値等価）: 窓内の successive-difference を **「平均RRの20%超(Malik流)」かつ Hampel/MAD 外れ値**でゲートし、単一の期外収縮/アーティファクト差分が30s窓を支配する**段差/針**を防ぐ。**拍は捨てない**＝HR/SDNN不変、2拍以上で必ず非null。RMSSDは補正済みRR前提（Task Force 1996／Kubios）。
- **範囲セレクタ＋カード集計**: 長期トレンド見出しの **`‹ ›` ステッパー1つ**が表示範囲を統括（`selectedRange`、`rmssd-h10n.range.v1`永続）。固定9段を広い→狭い順に順送り: **60日間/30日間/二週間/一週間/昨日/当日/12時間/6時間/3時間**（既定=当日）。`Nd`/`Nh`はnowからのローリング窓、`昨日`/`当日`はカレンダー日。**メイングラフは常に1秒詳細(~15分)固定**（旧 `selectedPeriod`＋メイン期間チップ＋`redrawMainPeriod`は撤去）。範囲は **5分/15分/30分の3トレンドグラフ**と**カード中央値/平均**に連動。カード（RMSSD/心拍/呼吸）タップで **現在→中央値→平均**（カードごと独立）。カード集計は `rangeStore()` が範囲に応じ最適ストア選択（**二週間/30日/60日=30分、それ未満=5分**）。長期範囲のため保持拡張: **trend15 max2880(≈30日)/trend30 max3000(≈62日)**。**初期描画は boot 初期化に任せる**——`activities`(let) 初期化前にトレンド再描画(`redrawTrend`等)を呼ぶと **TDZ で boot が落ち `RmssdBridge.start()` に到達せずエンジン未起動**になる（重要なハマりどころ）。
- **姿勢推定 ON/OFFトグル**（`設定→姿勢推定`、既定 **ON**、kv `postureEnabled`＋localStorage `rmssd-h10n.postureEnabled.v1` に永続）: **OFFでACCを一切購読しない**（`PolarBle.setAccEnabled`／`HrvEngine.setPostureEnabled`）。25Hz は H10 ACC の最小レートで、省電力の間欠でも周期的なACC起動コストを払い続けるため、**H10電池を最も節約できるのはACC完全停止**。**RR/HRは別系統(0x2A37)なのでRMSSD/呼吸/録音穴埋めは無影響**。OFF時は 姿勢・寝姿勢・歩数に加え **活動状態(body)も報告しない**（動きの根拠が皆無なので恒久「座位」や HR/HRVだけの「睡眠」誤判定を出さない＝`座りすぎ`通知も鳴らない）。UIの区別のため status に `posture.disabled` と `steps.reason`(`posture-off`/`power-save`) を追加（OFFと「ACC受信なし」は `Posture.Result` 上は同一）。OFF中は姿勢基準取り直し系＋省電力ボタンを `disabled` にする。
- **ACC間欠/省電力トグル**（`設定→省電力`、既定 **OFF**＝ACC連続）: 25Hz は H10 ACC の**最小レート**なので、ON時は ACC を **5s/30s の間欠**にして稼働を~83%削減（`PolarBle.setAccDutyCycle`／`HrvEngine.setPowerSave`／kv `powerSave` 永続）。ON中は **姿勢~30s更新・歩数オミット**（status `steps.disabled`→「省電力中」表示）。**RR/HR は別系統(0x2A37)で連続＝間欠化しない**が、ACC の start/stop が単一BLEリンク上で **RR を間接的に乱しうる**割の悪いトレードオフ→**既定OFF**（実機検証まで非推奨）。

## トレンド分析

`data/rmssd-u<N>-*.csv`（列: `user,wallClock,tMs,rr_ms,rmssd_ms,sdnn_ms,hr_bpm,rrCount,resp_brpm,resp_conf,corrected,state`）を解析。`corrected`はアーティファクト除去拍の累積。HR/RMSSDの min/avg/max と直近窓 vs 過去の差分で傾向を見る。安静時RMSSDの目安は20–50ms（高HR時は低下＝交感神経優位）。
