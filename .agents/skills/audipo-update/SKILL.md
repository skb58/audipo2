---
name: audipo-update
description: Audipo2（index.html）の機能追加・UI改善・バグ修正・バージョン更新・構文検証を行うときに使用する手順スキル。index.html の編集、新モーダル追加、音声/ピン/メトロノーム/チューナー改修、リリースノート更新、verify_audipo.py による検証時に必ず発動すること。
---

# Audipo2 改修・検証ワークフロー

`index.html` は約 54,000 行（2.3MB 超）の単一 HTML アプリです。全体を毎回読み込まず、ピンポイント調査 → 最小差分編集 → 自動検証の手順で安全に更新します。

## 1. 事前調査（トークン節約＆事故防止）
1. まず `docs/architecture.md` のセクションマップを確認し、変更対象のエリア（CSS / HTML / JS / 状態 / イベントリスナー）を特定する。
2. `index.html` に対して関数名・DOM ID・クラス名で検索（grep / Python）し、対象周辺の必要な行だけを読む。
3. 同じパターンが既存コードにある場合は必ず流用する（例: 長押し処理、`open*Modal` / `close*Modal`、`.quick-pop-card`、`.wave-mini-*` 等）。

## 2. 実装チェックリスト
編集時は以下を漏れなく確認する:
- [ ] **DOM ID 一意性**: 新規追加する `id="..."` が既存と重複していないこと。JS から `getElementById()` で参照する ID が HTML に実在すること。
- [ ] **3テーマ CSS 対応**: ダーク標準に加え、`body.theme-light`（および必要に応じ `body.theme-clean` / `body.theme-monotone`）のスタイル定義を追加したこと。
- [ ] **戻るボタンガード**: 新規モーダルを追加した場合、`countOpenBackModals()` と `handleAppBackAction()` に適切な z-index 順で登録したこと。
- [ ] **設定の保存・復元**: 新規設定を追加した場合、`state` 初期値・`saveAppPrefs()`・`loadAppPrefs()`・起動時 UI 同期（`runAppBootstrap` 付近）を更新したこと。
- [ ] **横画面鍵盤没入モード配慮**: 波形画面上に新しい常駐バーを追加した場合、`body.kbd-immersive` の非表示セレクタに追加したこと。
- [ ] **ネイティブ確認ダイアログ不使用**: `alert` / `confirm` / `prompt` を使わず、`showToast()` またはカスタムモーダルで完結させたこと。
- [ ] **ピン保護**: ピンを削除・上書きする経路では `pushPinTrashSnapshot(...)` を呼んでいること。

## 3. バージョン採番（5 箇所同時更新）
変更を反映したら、現在の `APP_VERSION`（例: `v163`）を `+1` し、次の 5 箇所をすべて一致させる:
1. `<meta name="app-version" content="vNNN">`
2. `<div id="settingsVersionLabel" class="engine-desc mono">現在: vNNN</div>`
3. `<p id="whatsNewSub" class="whats-new-sub mono">vNNN に更新されました</p>`
4. `const APP_VERSION = 'vNNN';`
5. `APP_RELEASE_NOTES` 配列の先頭に `{ version: 'vNNN', verNum: NNN, date: 'YYYY/MM/DD', title: '...', items: [...] }` を追加

## 4. 自動検証（必須）
編集後、必ず同梱の検証スクリプトを実行する:

```bash
python3 .agents/skills/audipo-update/scripts/verify_audipo.py index.html
```

このスクリプトは以下をすべて検証します:
- `\r`（CRLF）や `\x00` の混入がないこと
- `<style>` / `<script>` が各 1 つであること
- CSS 波括弧の整合性
- メイン JS の括弧・文字列・正規表現・テンプレートリテラルの構文整合性
- 5 つのインライン Worker / AudioWorklet（OPFS / WAV Scan / Vocoder / Rec Direct / Rec Worklet）の個別構文整合性
- HTML 内 DOM ID の重複 0 件
- JS 内 `getElementById('...')` の参照先欠損 0 件
- 上記 5 箇所のバージョン文字列の完全一致

検証エラーが出た場合は修正し、**PASS するまで完了報告しないこと**。

## 5. ドキュメント同期・公開＆報告
- 画面構成・操作仕様・永続化キー・重要ロジックが変わった場合は `docs/architecture.md` を最新化する。
- `verify_audipo.py` にパスしたら、作業ブランチをプッシュして PR を作成し、`main` へマージする（`--squash --delete-branch`）。
- `gh run list` / `gh api repos/skb58/audipo2/pages/builds/latest` で GitHub Pages（`pages-build-deployment`）のデプロイ成功を確認し、公開 URL（`https://skb58.github.io/audipo2/`）が最新コミットになったことを確かめる。
- ユーザーには変更内容（日本語・箇条書き）、検証結果（バージョン・サイズ・検証項目）、および `https://skb58.github.io/audipo2/` への反映完了を簡潔に報告する。
