---
name: fork-device-commands
description: 【fork 独自】tak0kada/echo-muse で追加した Muse 向け端末コマンド（アラーム、画面表示、状態、カメラ、アプリ操作。音量・明るさ・メディア操作は本家のコマンドを使う）を追加・変更する。
---

# fork 独自の端末コマンドの追加と変更

このスキルは fork（`tak0kada/echo-muse`）で追加したもので、本家（`nuitsjp/echo-muse`）にはない。
公式 Gadget SDK への追随には、本家の `muse-upstream-sync` を使う。
作業ブランチは `origin/dev` から切り、`dev` 宛ての PR にする。積み重ね PR は作らない。
レビュー依頼と結果の記録は `docs/fork-policy.md` に従い、結果は PR コメントに残す。変更後は新しい head SHA で再レビューを受ける。

1. `docs/device-commands.md` を読み、設計、制限、レビュー時の確認項目を把握する。
2. `app/src/main/java/jp/nuits/echomuse/device/` に `DeviceCommandModule` を作るか、既存のモジュールを変更する。
   新しいモジュールは `DeviceCommands.kt` の一覧に1行足す。本家のファイルへの変更は最小限にする。
3. 操作の直前に毎回 `scope.ensureValid()` を呼ぶ。`Exception` を捕捉する `try` の内側では呼ばない。
   メインスレッドに渡した処理では例外を投げず、`scope.isValid()` で判定する。
4. 入力の検証と、処理の途中でペアリングが解除された場合の単体テストを追加する。通信を伴う場合は、実際のネットワークに接続せず偽の応答を使う。
5. `docs/device-commands.md` のコマンド一覧を更新し、次の検証を実行する。実機で確認していない項目は、未確認と報告する。

~~~sh
./gradlew testDebugUnitTest assembleDebug
~~~

文書、画面の文言、PR は日本語、コードのコメント、ログ、コマンドの説明、コミットメッセージは英語で書く。
解錠、シェルの実行、任意の画面操作、通知なしの撮影は追加しない。
認証情報やトークンを参照・出力・コミットしない。検証には合成データを使う。
