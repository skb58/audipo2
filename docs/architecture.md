# Audipo2 設計・仕様リファレンス (`v171` 時点)

本書は `index.html`（単一 HTML アプリ / 約 56,600 行 / 2.42MB）の全体構成、操作仕様、データ永続化、音声処理、コード上の主要セクション位置をまとめた引き継ぎ用リファレンスです。

---

## 1. 画面レイアウト構成（上から下へ）

1. **トップヘッダーバー (`.app-header`)**
   - 曲タイトル＋サブ情報（タップで「ファイルのプロパティ」モーダルを開く）
   - 録音 / 開く（統合オープンハブ） / 保存 / お気に入りブックマーク / シェア
2. **上部スワイプワークスペース (`.upper-pager-viewport`)** — 通常 5 ページ / 比較モード時 6 ページ
   - **Page 0 (最左)**: 鍵盤（縦 1 オクターブ / 横画面全画面 2 オクターブ・ピアノ/電子音/フルート/バイオリン・移調・A4基準・持続）
   - **Page 1 (左)**: **上端固定クイックジャンプバー (`#page1QuickNav`・スクロール連動＆稼働ドット付)** ＋ 2大ゾーン枠（**PITCH 音程ツール `#page1ZoneTuner`**: マイク専用クロマチックチューナー＋ドローン基準音カード `#droneCard`〔12音タップ即発音・再タップ停止、Oct 3〜6、複数同時選択和音（単音/純正3度/純正5度/Oct）、音量スライダー直接配置、音色ボタンから音色・音名表記メニュー、A4はチューナーと自動連動〕 ／ **区切りディバイダー** ／ **RHYTHM メトロノーム `#page1ZoneMetro`**: 振り子・拍子・音符分割・無音小節・音色・音量）
   - **Page 2 (中央・デフォルト)**: 全体マルチ行波形（`#overviewCanvas`） / YouTube 公式 IFrame 練習モード（`#ytStageWrap`） / 起動画面
   - **Page 2.5 (動的・比較モードON時のみ)**: 比較 B 波形（Deck B・自分の録音や別音源をお手本 A と聴き比べ）
   - **Page 3 (右)**: ピン一覧（色絞り込み・曲の始まり/終わり自動検出・編集・全削除）
   - **Page 4 (最右)**: 文字起こし（スマホ AI Whisper / Gemini API・演奏スキップ・発話区切り・トークン使用量モニター）
3. **スリム常駐バー（波形下に必要時のみ表示・高さ 27px）**
   - **スリムメトロノームバー (`#waveMiniMetroBar`)**: メトロノーム動作中（メトロページ以外）に表示。拍に同期して光の玉が左右に滑らかに往復（1拍目=金、通常拍=青、無音小節=紫）。タップでメトロノーム設定、右端「停止」で OFF。
   - **スリムドローンバー (`#waveMiniDroneBar`)**: ドローン基準音動作中（Page 1 以外）に表示。現在音名・純正5度・周波数を表示し、タップで中央ポップアップ設定 (`#droneQuickModal`)、右端「停止」で OFF。
   - **スリムチューナーバー (`#waveMiniTunerBar`)**: 再生音専用ミニチューナー（左下チューナーボタンで ON/OFF）。
4. **拡大波形ペイン (`#zoomPane` / 折りたたみ可)**
   - 先頭無音スキップ切替 / 波形縦倍率 / ズーム幅リセット / 折りたたみ
5. **ステータスバー (`.status-bar`)**
   - プレイリスト番号 / 現在時刻・総時間 / 音量ブースト / スローエンジン切替 / 再生順序（1曲・全曲・曲末停止・シャッフル）
6. **区間アクションバー (`.section-action-bar`)**
   - 現在区間表示 / 区間スキップ / 区間削除（黄〜黄） / 無劣化結合 / 比較 A/B 切替
7. **下部 3×7 操作グリッド (`.control-footer`)**
   - **Row 1**: 緑⇔黄相互変換 / 緑ピンへ移動 / 前の黄ピン / 黄ピン追加・削除（長押しで編集） / 次の黄ピン / **速度表示ボタン (`#btnSpeedPitch`・タップで速度変更専用ポップアップを画面中央表示)** / フォルダを開く
   - **Row 2**: 区間 A-B リピート / 曲頭・前マーカー / 3秒戻し / 再生・一時停止 / 3秒送り / 次の曲 / リバーブ切替
   - **Row 3**: **カスタマイズ可能な速度プリセット 4 個（短押し=速度適用、長押し=ボタンの速度を 0.25x〜2.00x で変更・記憶）** / **クイックメトロノームボタン (`#btnMiniMetroToggle`・タップ=ON/OFF、長押し=設定ポップアップを画面中央表示)** / スリムチューナー ON/OFF / 詳細設定（4タブスワイプ）

---

## 2. 音声再生・録音・編集エンジン

### 再生パス（自動切替）
- **1.00x・ピッチ ±0・FXなし**: OS ネイティブ `<audio id="audioEl">` 直結（大容量ファイルでも音割れ・遅延なし）。
- **スロー再生 / ピッチ変更**: `VOCODER_WORKLET_CODE`（AudioWorklet）
  - `natural`: 生音 WSOLA 波形相関接続（標準・おすすめ）
  - `crisp`: 短窓 WSOLA（21ms・アタック明瞭）
  - `balanced` / `smooth`: 位相ボコーダー
- **大容量 WAV**: `wavMeta` と `rawBlob.slice` によるゼロコピー波形解析（`wavWorkerCode`）およびゼロコピー区間削除。
- **YouTube 公式モード**: YouTube IFrame API + 透過ジェスチャーシールド（スワイプ移動と動画タップの両立）。

### 録音エンジン
- **Direct TrackProcessor Worker (`REC_DIRECT_WORKER_CODE`)** または **AudioWorklet (`REC_WORKLET_CODE`)** による高音質 Raw PCM（16bit / 24bit WAV、デフォルト 24bit・入力ゲイン 1.0x）。直結 Worker は起動完了（`ready`）後に Blob URL を解放し、エラー・無フレーム監視（900ms）で AudioWorklet へ自動フォールバック、停止時は末尾バッファを即時フラッシュする。
- 録音先のデフォルトは **波形 A（メイン）**。録音中画面または設定から 波形 A / 比較 B を切り替えると `lastRecTargetDeck` として記憶され、次回以降の録音にも引き継がれる。

### 区間削除・無劣化結合
- **区間削除 (`executeCutYellowSection`)**: 削除前状態をゴミ箱へ退避し、後半削除時は前半ピンを維持、前半削除時は後半ピンを削除長ぶん自動シフト。元ファイルのピン記憶は保持し、エクスポート保存時に新ファイルへ調整後ピンを紐づけ。
- **無劣化結合**: 同一フォーマット WAV のバイナリ結合（Path A）または最高 SR 24bit ロスレス結合（Path B）。

---

## 3. データ永続化とピン 4 重保護

ファイル識別キーは `(fileSize, duration)` のフィンガープリント（`makeFileFingerprint`）。YouTube は `yt:<videoId>`。

### ピン記憶 4 重保護 + ゴミ箱 + レスキュー
1. **専用 Pin Vault IndexedDB**: `audipo2_pins_vault_v1` (`pins_vault` / `pin_memory_map_v1`)
2. **Session IndexedDB**: `audipo2_session_db_v1` (`session_store` / `file_memory_map_v1`)
3. **OPFS Worker ミラー**: `workerCode` 経由でオリジンプライベートファイルシステムへ非同期退避
4. **`localStorage` 即時ミラー**:
   - `audipo2_file_memory_v1`（メイン記憶）
   - `audipo2_pins_compact_mirror_v1`（コンパクトミラー）
   - `audipo2_active_mem_snapshot_v1`（再生中スナップショット）
   - `audipo2_pin_rescue_shadow_v1`（同名レスキュー用シャドウ）
   - `audipo2_pin_trash_v1`（削除・区間削除・上書き直前のゴミ箱）

### その他の主な `localStorage` キー
- `audipo2_app_prefs_v1`: アプリ設定（テーマ・エンジン・メトロノーム・チューナー・ドローン基準音 `droneNote` / `droneOctave` / `droneHarmonies` / `droneTimbre` / `droneNotation` / `droneVolume`・カスタム速度プリセット `customSpeedPresets` / `customYtSpeedPresets` 等）
- `audipo2_last_session_v1` / `audipo2_temp_session_state_v1` / `audipo2_compare_b_temp_state_v1`: 前回セッション復元
- `audipo2_fav_folders_v1` / `audipo2_open_history_v1` / `audipo2_bookmarks_v1` / `audipo2_native_uri_map_v1`: 開くハブ・履歴・ブックマーク・Android SAF URI マップ
- `audipo2_gemini_api_key_v1` / `audipo2_gemini_usage_v1` / `audipo2_transcripts_v1`: 文字起こし関連
- `audipo2_last_seen_version_v1`: 更新通知（What's New）の既読バージョン管理

---

## 4. Android ネイティブブリッジ (`window._AudipoAndroidBridge`)
- APK（Android WebView Shell）内で実行された場合のみ起動時に自動有効化（`window.__AUDIPO_NATIVE_APP__ = true`）。
- 機能: ローカルストリーミング HTTP サーバー経由の 0-copy 大容量ファイル読込・前回画面復元・SAF お気に入りフォルダ永続アクセス・MediaStore ダウンロード保存・ダイレクトシェア・OS「開く／共有」受信。
- 通常ブラウザ（PWA / GitHub Pages）では自動で Web 標準 API（File System Access API / `<input type="file">` / Web Share API / Blob ダウンロード）にフォールバックする。

---

## 5. `index.html` 主要コードマップ（`v164` 基準の目安行番号）

| エリア / セクション | 目安行 | 主な内容 |
| :--- | :---: | :--- |
| `<style>`（ダーク＋3テーマ上書き） | L16〜12120 | 基本スタイル、ドローンカード/バー、スリムメトロ/チューナー、`.modal-backdrop.modal-center`、ライトテーマ (`body.theme-light` / `.theme-clean` / `.theme-monotone`) |
| メイン画面 HTML | L12130〜13360 | ヘッダー、上部スワイプ 5+1 ページ（チューナー＋ドローン＋メトロ）、スリムバー3種、拡大波形、ステータスバー、3×7 操作グリッド |
| モーダル HTML（#5〜#30） | L13365〜15725 | 設定4タブ、マーク編集、保存/シェア、開くハブ、結合、プロパティ、ピンレスキュー、速度専用(#27)・速度ボタン編集(#28)・メトロノーム設定(#29)・ドローン基準音(#30) |
| Android ネイティブブリッジ | L15735〜 | `_AudipoAndroidBridge` アダプタ、NativeUriBlob |
| 比較モード (Deck A/B) | L16140〜 | デッキ切替・状態スワップ |
| DOM 参照・`state` 初期化 | L16630〜17250 | `getElementById` 群、`state` オブジェクト |
| ピン記憶・ゴミ箱・レスキュー・`saveAppPrefs` | L17450〜19870 | 4重保護、OPFS Worker、`saveAppPrefs` / `loadAppPrefs` |
| Web Audio・WSOLA / ボコーダー | L20330〜22890 | `VOCODER_WORKLET_CODE`、再生経路切替、リバーブ/LPF/ブースト |
| PCM ピラミッド・WAV ストリーミング | L22895〜26755 | `wavWorkerCode`、`loadAudioBlob` |
| 保存・エンコード・ピン出力/シェア | L26760〜30650 | WAV/M4A/OGG 書出、ピン JSON/URL 共有 |
| 録音エンジン | L30655〜32170 | `REC_DIRECT_WORKER_CODE`、`REC_WORKLET_CODE` |
| ピン操作・自動検出・区間削除・結合 | L32175〜34490 | 緑⇔黄変換、`executeCutYellowSection`、無劣化結合、マーク編集 |
| 再生制御・速度プリセット・描画ループ | L34495〜37015 | `updateSpeedPresetsUI`、`openSpeedQuickModal`、`openSpeedPresetEditModal`、Overview/Zoom Canvas |
| YouTube モード・設定・文字起こし | L37020〜40660 | YouTube IFrame、4タブ設定、Whisper / Gemini 文字起こし |
| 鍵盤・メトロノーム・ドローン・チューナー | L40665〜44250 | 鍵盤、メトロノーム、ドローン基準音 (`startDrone`/`stopDrone`/`updateDroneUI`)、YIN チューナー |
| ブックマーク・お気に入りフォルダ・履歴 | L44255〜48130 | 開くハブ、ファイルリネーム/移動、最近の履歴 |
| イベントリスナー登録 | L48135〜53740 | 全ボタン・長押し・モーダル、`APP_VERSION` / `APP_RELEASE_NOTES`（L48808付近）、ヘルプ(?)、プロパティ |
| ピンレスキュー・全体バックアップ・戻るガード | L53745〜55450 | フルバックアップ、`countOpenBackModals` / `handleAppBackAction`、`runAppBootstrap` |
