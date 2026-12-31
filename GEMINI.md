# Audipo2 プロジェクト開発ルール (GEMINI.md)

このリポジトリは、楽器練習（フルート等のクラシック・一般楽曲）向けの単一HTML Webアプリ / PWA / Android WebView シェルアプリ **Audipo2** のソースコードです。
改修・機能追加・バグ修正を行う際は、以下のルールを必ず厳守してください。

詳細仕様・コードマップは `docs/architecture.md`、設計判断・過去の経緯・地雷マップは `docs/decisions.md`、改修〜検証の手順は `.agents/skills/audipo-update/SKILL.md` を参照してください。

---

## 1. アーキテクチャ絶対原則
- **単一ファイル完結**: アプリ本体は `index.html` 1ファイルに HTML / CSS / JS / 5つのインライン Worker・AudioWorklet をすべて内包する（`<style>` 1個・`<script>` 1個を維持）。
- **外部 CDN / ビルドツール禁止**: npm ビルドや外部 CSS/JS CDN に依存しない。ローカル・オフライン動作を最優先とする（例外: YouTube IFrame API、Whisper ONNX モデル取得、Gemini API 等の明示的なオンライン機能）。
- **文字コード・改行**: UTF-8（BOM なし）、改行コードは **LF のみ**（`\r` および `\x00` 混入厳禁）。
- **ゼロOOM意識**: 数百MB〜1.7GB超の WAV / 圧縮音声でもスマホで落ちないストリーミング・ゼロコピー設計（`wavMeta` / `rawBlob.slice` / ピラミッドキャッシュ / Native URI Blob）を壊さない。

## 2. UI / UX・モバイル操作ルール
- **`alert()` / `confirm()` / `prompt()` 禁止**: 確認や通知は必ずアプリ内のカスタムモーダルまたは `showToast()` を使用する。
- **3テーマ完全対応必須**: 以下の3テーマすべてで視認性とコントラストを保つこと。新しい UI 要素・モーダルを追加したら必ずライトテーマ上書き CSS も同時に書く。
  1. ダーク（標準・デフォルト）
  2. ミルキーピンク（`body.theme-light.theme-clean`）
  3. モノトーン（`body.theme-light.theme-monotone`）
- **モーダル配置の使い分け**:
  - 文字入力やスクロールが多い大型モーダル: `.modal-backdrop`（上寄せ：ソフトキーボードに隠れにくい）
  - 下部操作ボタンから開くコンパクトポップアップ（速度変更・速度プリセット編集・メトロノーム設定等）: `.modal-backdrop.modal-center`（画面中央配置）
- **Android 戻るボタンガード登録必須**: 新しいモーダルを追加したら、必ず `countOpenBackModals()` と `handleAppBackAction()` の両方に z-index 優先順で閉じる処理を追加する。
- **長押し操作の実装規約**: `pointerdown`（460ms タイマー）＋移動キャンセル（12px超）＋`suppressClick` フラグ＋`contextmenu` 抑止＋`navigator.vibrate(12)` を使い、短押しクリックと誤爆させない。

## 3. ユーザーデータ・ピン保護ルール
- **ピン記憶を絶対に失わせない**: ピン記憶は 4重保護（専用 Pin Vault IDB / Session IDB / OPFS / `localStorage` 即時ミラー）＋削除前ゴミ箱（`pushPinTrashSnapshot`）＋ `allowPinDecrease` ガードで守られている。ピンを上書き・削減する操作の前には必ずゴミ箱スナップショットを取ること。
- **設定の永続化**: 新しいユーザー設定を `state` に追加したら、`saveAppPrefs()` と `loadAppPrefs()` の両方に保存・復元処理（安全なデフォルト値と範囲クランプ付き）を追加する。
- **Android ネイティブ連携の互換維持**: `window._AudipoAndroidBridge`（APK/WebView 実行時）と通常ブラウザ（PWA）の両方でエラーなく動くよう、ネイティブ API 呼び出しは必ずフォールバックを残す。

## 4. バージョン更新と検証（必須）
`index.html` を変更したら、毎回必ず次を実行すること。
1. バージョン番号を 1 つ上げる（例: `v163` → `v164`）際、以下 **5 箇所すべて** を一致させる:
   - `<meta name="app-version" content="vNNN">`
   - `<div id="settingsVersionLabel" ...>現在: vNNN</div>`
   - `<p id="whatsNewSub" ...>vNNN に更新されました</p>`
   - `const APP_VERSION = 'vNNN';`
   - `const APP_RELEASE_NOTES = [ { version: 'vNNN', verNum: NNN, ... }, ... ]`（先頭に最新エントリを追加）
2. 検証スクリプトを実行し、すべての検査をパスすることを確認する:
   ```bash
   python3 .agents/skills/audipo-update/scripts/verify_audipo.py index.html
   ```
3. 画面構成・ストレージ構造・主要機能に変更があった場合は、`docs/architecture.md` もあわせて更新する。
4. 検証にパスしたら、作業ブランチから PR を作成して `main` にマージし、GitHub Pages（`pages-build-deployment`）のビルド完了を確認して `https://skb58.github.io/audipo2/` から最新版へアクセスできる状態まで反映する。
