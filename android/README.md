# Audipo2 Android アプリ（WebView シェル）

GitHub Pages (`https://skb58.github.io/audipo2/`) を読み込みつつ、以下のネイティブ機能を提供します。

- **50MB 制限なしの直接共有（Quick Share 等）**: 未編集ファイルはコピー不要で即時共有、変換済みファイルも容量制限なしで共有
- **1.7GB 超ファイルの無コピー自動復元**: Android SAF の永続権限を使い、次回起動時に確認画面なしで前回の再生画面を即座に復元
- **普段のアップデートは `index.html` のみ**: APK の再インストールは不要で、`index.html` を更新するだけで自動反映

## 導入手順
1. この ZIP の中身を `skb58/audipo2` リポジトリ直下へ上書き配置して Push
2. GitHub の **Actions** タブ → **Build Audipo2 Android APK** 完了後に **Artifacts → `Audipo2-APK`** から `Audipo2.apk` をダウンロード
3. スマホで `Audipo2.apk` を開いてインストール
4. 既存 PWA のピン・ブックマークを引き継ぐ場合は、PWA 側「設定 → バックアップ保存 (.json)」からアプリ側「バックアップファイルから復元」を1回実行
