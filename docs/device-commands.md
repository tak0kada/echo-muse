# Muse 向け端末コマンド

Muse は、端末が `link.register` の `commands_v2` で登録したコマンドを `link.invoke` で呼び出す。
本家のコマンドは `device.health` と `display.card` だけで、アラームの設定、照明の操作、端末の状態の読み取りはできない。
この文書では、追加したコマンドの構成、Echo Show 5 での設定手順、レビュー時の確認項目を説明する。

## ブランチ

機能ごとに PR を分け、すべて `origin/dev` を base にする。共通基盤（`DeviceCommands`、`CommandScope`、`NoticeActivity`、`IntegrationSecrets`、この文書）を先に `dev` にマージしてから、機能ごとの PR を出す。積み重ね PR と `integration/device-commands` は使わず、ビルドして端末に入れるのは `dev` を使う。

## 設計

- `device/DeviceCommands.kt` が `DeviceCommandModule` の一覧を持つ。機能を追加するときは、モジュールを1つ作り、一覧に1行足す。サービスは各モジュールの仕様を `commands_v2` に、案内文を `device.guide` にまとめる。コマンド名の重複は起動時に検出して失敗させる。
- コマンドはバックグラウンドで実行する。モジュールは `DeviceResult.ok(payload)` または `DeviceResult.error(code, message)` を返す。例外は呼び出し側で `internal_error` に変換する。
- コマンドの実行中にペアリングが変わることがある。モジュールは `CommandScope` を受け取り、操作の直前に毎回 `ensureValid()` を呼ぶ。ペアリングの解除後や再ペアリング後は処理を中断し、`unpaired` を返す。
- 全画面の表示は `NoticeActivity` に集約し、アラーム、メッセージ、撮影通知で共用する。アラーム音はアラーム用の音量で鳴らす。読み上げには Android の TTS を使い、日本語音声がなければ文字だけを表示する。読み上げ中はアラーム音を止め、終了や失敗の通知を受けたら再開する。
- Muse が実行できる操作は意図的に絞る。シェル、ユーザー補助サービス、スマートロックの解錠、無音の撮影は提供しない。

## コマンド

以下の一覧には、後続の機能別 PR で追加する予定のコマンドを含む。本 PR（`feat/device-commands`）は共通基盤のみで、コマンドは追加しない。

| コマンド | 動作 | 制限 |
| --- | --- | --- |
| `alarm.set` | `HH:MM` にアラームを設定（`date`、`repeat`（none / daily / weekdays / weekends）、`label`、`message` は任意） | タイマーと合わせて30件まで。120秒鳴動。過去の日時は拒否 |
| `alarm.list` / `alarm.cancel` | 一覧、`id` または `all` による取り消し | |
| `timer.start` | `seconds` 秒のカウントダウン | 1〜86400秒 |
| `timer.list` / `timer.cancel` | 残り秒数つきの一覧、取り消し | |
| `display.message` | タイトルと本文を全画面で表示 | タイトル40文字、本文400文字、3〜600秒 |
| `screen.brightness` | 明るさの読み取り、`percent` による設定 | 約1%が下限。`WRITE_SETTINGS` が必要 |
| `audio.volume` | メディア音量とアラーム音量の読み取り、`percent` による設定 | |
| `device.status` | マイクのミュート、通話、画面、音量、周囲の照度の読み取り | 読み取り専用。Muse からミュートは解除できない |
| `camera.snapshot` | 640x480 以下の JPEG 1枚と平均輝度 | 先に画面で通知し、表示できなければ撮影しない。シャッター音あり、連写なし |
| `app.list` / `app.launch` | アプリ名またはパッケージ名でアプリを起動 | ランチャーに表示されるアプリの通常起動のみ |
| `media.control` | 再生、一時停止、再生と一時停止の切り替え、次、前、停止のメディアキー | |

SwitchBot と Nature Remo は直接実装せず、Home Assistant または外部ハブ経由の汎用コマンドとして別途追加を検討する。

アラームは `AlarmManager.setAlarmClock` で登録し、サービスの初期化時に登録し直す。
サービスは `BootReceiver` から起動するため、端末の再起動後も登録し直される。
アプリの停止中に過ぎた1回限りのアラームは、10分未満の遅れならすぐに鳴らし、それより古いものは破棄する。

## 端末の設定

1. デバッグ APK をビルドして導入する。これまでと同じデバッグ鍵で署名すれば、ペアリングと設定は残る。

   ```sh
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

2. バックグラウンドからの通知表示を許可する。

   ```sh
   adb shell appops set jp.nuits.echomuse SYSTEM_ALERT_WINDOW allow
   ```

3. 画面の明るさの変更を許可する。

   ```sh
   adb shell appops set jp.nuits.echomuse WRITE_SETTINGS allow
   ```

4. `camera.snapshot` を使う場合は、カメラを許可する。

   ```sh
   adb shell pm grant jp.nuits.echomuse android.permission.CAMERA
   ```

5. SwitchBot や Nature Remo を使う場合は、PC で `integrations.json` を作り、アプリの専用領域にコピーする。このファイルは Git の管理対象外にしてある。

   ```json
   {
     "switchbot": { "token": "...", "secret": "..." },
     "nature": { "token": "..." }
   }
   ```

   ```sh
   adb push integrations.json /data/local/tmp/integrations.json
   adb shell run-as jp.nuits.echomuse cp /data/local/tmp/integrations.json files/integrations.json
   adb shell rm /data/local/tmp/integrations.json
   ```

   PC 側のファイルは、安全な場所で保管しないなら削除する。
6. アプリを再起動する。次の `link.register` で、新しいコマンド一覧が Muse に届く。`adb shell am force-stop jp.nuits.echomuse` を実行してから起動し直す。

## レビュー時の確認項目

- コマンド名は小文字のドット区切りで48バイト以内とし、型は `string, integer, number, boolean, object, array` のいずれかにする。説明文から、Muse がコマンドを使う場面を判断できる。
- すべての処理が入力を検証し、不正な入力には例外ではなくエラーを返す。
- トークンや署名をログや応答に含めない。
- 通信にはタイムアウトがあり、メインスレッドでは実行しない。画面の操作はメインスレッドに渡す。
- 端末の再起動後やアプリの更新後もアラームが残る。登録し直す処理は、サービスの初期化時に `DeviceCommands.onAppStart` から呼ばれる。
- 危険な操作を含まない。解錠、ランチャーにないアプリの起動、画面通知とシャッター音のない撮影はできない。
- マニフェストの変更は、各機能に必要なものだけにする。
