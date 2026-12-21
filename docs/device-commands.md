# Muse 向け端末コマンド

Muse は、端末が `link.register` の `commands_v2` で登録したコマンドを `link.invoke` で呼び出す。
本家のコマンドは `device.health` と `display.card` だけで、アラームの設定、照明の操作、端末の状態の読み取りはできない。
この文書では、追加したコマンドの構成、Echo Show 5 での設定手順、レビュー時の確認項目を説明する。

## 設計

- `device/DeviceCommands.kt` が `DeviceCommandModule` の一覧を持つ。機能を追加するときは、モジュールを1つ作り、一覧に1行足す。サービスは各モジュールの仕様を `commands_v2` に、案内文を `device.guide` にまとめる。コマンド名の重複は起動時に検出して失敗させる。
- コマンドはバックグラウンドで実行する。モジュールは `DeviceResult.ok(payload)` または `DeviceResult.error(code, message)` を返す。例外は呼び出し側で `internal_error` に変換する。
- コマンドの実行中にペアリングが変わることがある。モジュールは `CommandScope` を受け取り、操作の直前に毎回 `ensureValid()` を呼ぶ。ペアリングの解除後や再ペアリング後は処理を中断し、`unpaired` を返す。
- 全画面の表示は `NoticeActivity` に集約し、アラーム、メッセージ、撮影通知で共用する。アラーム音はアラーム用の音量で鳴らす。読み上げには Android の TTS を使い、日本語音声がなければ文字だけを表示する。読み上げ中はアラーム音を止め、終了や失敗の通知を受けたら再開する。
- 撮影は利用者が明示的に依頼したときだけ行う。通知画面が表示されたことを確認してからカメラを開き、撮影終了まで通知を維持する。通知が閉じられた場合やペアリングが解除された場合は撮影を中止し、一時ファイルを残さない。静止画は `Pictures/EchoMuse`、動画は `Movies/EchoMuse` に保存する。保存するのは最新の静止画20枚・動画5本までとし、古い撮影ファイルから自動で削除する。暗い静止画は標準の照度センサー（`Sensor.TYPE_LIGHT`）を短時間読み、部屋の暗さとシャッター閉の可能性を区別する。
- Muse が実行できる操作は意図的に絞る。シェル、ユーザー補助サービス、スマートロックの解錠、無音の撮影は提供しない。

## コマンド

以下の一覧には、後続の機能別 PR で追加する予定のコマンドを含む。共通基盤には個別コマンドは登録されていない。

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
| `camera.snapshot` | 640x480 以下の JPEG 1枚と平均輝度。既定で `Pictures/EchoMuse` に保存し、`save=false` で保存を省略 | 先にライブプレビュー付きの画面で通知し、3秒のカウントダウン後に撮影する。表示できなければ撮影しない。通知は撮影終了まで維持し、閉じられたら `notice_closed` で中止。シャッター音あり、連写なし。撮影後にも完了通知を出す。画像が暗い場合は照度センサーも読み、`dark_reason` を `shutter_closed`（室内が明るい）、`dark_room`（室内も暗い）、`unknown`（照度取得不可）のいずれかで返す。`likely_shutter_closed` は `shutter_closed` と `unknown` のとき true |
| `camera.clip` | 1〜10秒（既定5秒）の MP4 動画を `Movies/EchoMuse` に保存。録画直前のプレビュー画像を `thumbnail_jpeg_base64` で返す。音声は既定で含み、`include_audio=false` で無音にできる | 先にライブプレビュー付きの画面で通知し、プレビュー表示のまま3秒のカウントダウン後に録画する。表示できなければ録画しない。通知は録画終了まで維持し、閉じられたら中止。録画中は右上に赤い丸と `REC 残りN秒` を表示し、開始・停止音あり。プレビューと録画は同じ画角（フルクロップ・手ぶれ補正OFF）で切り替える。録画前にフレームと照度で確認し、`shutter_closed` なら録画せず中止。音声ありはハードウェアミュートで `mic_muted`、ビデオ通話中は Muse の音声を保留できないため `busy`。プレビューを表示できなければ `indicator_unavailable` で撮影しない。音声通話中はそのまま録画し、通話は切らない。Muse が話し終えるのを待ってから撮影画面を出し、そこから完了通知が閉じるまで通話マイクの送信と Muse の声を止める（写真も同じ。届いた声は流さず、文字だけ Muse の画面に出る）。音声ありの録画中は Echo Muse の音声ループも止める（動画の音声は端末のマイクで録る）。録画中のペアリング解除で停止し、ファイルを残さない。最大10秒、20MB |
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

4. `camera.snapshot` / `camera.clip` を使う場合は、カメラを許可する。`camera.clip` の音声あり録画にはマイク権限（`RECORD_AUDIO`）も必要。

   ```sh
   adb shell pm grant jp.nuits.echomuse android.permission.CAMERA
   adb shell pm grant jp.nuits.echomuse android.permission.RECORD_AUDIO
   ```

5. この LineageOS では、物理シャッターを開けると Android のシステムカメラが自動起動する。Echo Muse からカメラを使う場合は、必要に応じてシステムカメラを無効化する（戻すときは `pm enable`）。

   ```sh
   adb shell pm disable-user --user 0 com.android.camera2
   # 戻す場合
   adb shell pm enable com.android.camera2
   ```

6. アプリを再起動する。次の `link.register` で、新しいコマンド一覧が Muse に届く。`adb shell am force-stop jp.nuits.echomuse` を実行してから起動し直す。

SwitchBot や Nature Remo などの外部連携の設定は、後続 PR で定義する。

## レビュー時の確認項目

- コマンド名は小文字のドット区切りで48バイト以内とし、型は `string, integer, number, boolean, object, array` のいずれかにする。説明文から、Muse がコマンドを使う場面を判断できる。
- すべての処理が入力を検証し、不正な入力には例外ではなくエラーを返す。
- トークンや署名をログや応答に含めない。
- 通信にはタイムアウトがあり、メインスレッドでは実行しない。画面の操作はメインスレッドに渡す。
- 端末の再起動後やアプリの更新後もアラームが残る。登録し直す処理は、サービスの初期化時に `DeviceCommands.onAppStart` から呼ばれる。
- 危険な操作を含まない。解錠、ランチャーにないアプリの起動、画面通知とシャッター音のない撮影はできない。動画は1回10秒までで、連続録画やバックグラウンドでの無通知録画をしない。
- 撮影中に通知を閉じた場合、ペアリング解除、カメラ切断、録画エラーが起きた場合は中止してエラーを返し、カメラとレコーダーを解放する。録画途中の切断を成功として返さない。
- 撮影ファイルは MediaStore の `Pictures/EchoMuse` / `Movies/EchoMuse` に保存し、一時ファイルを残さない。保存に失敗した場合はエラーを返す。
- マニフェストの変更は、各機能に必要なものだけにする。

## 実装上の注意（Echo Show 5）

- `NoticeActivity` は `singleTask` なので、表示中の通知（完了通知やアラームなど）に撮影通知が届くと同じ画面が使い回される。プレビューの有無が変わるときはレイアウトを作り直し、古いプレビューを解放する。
- 撮影画面は通知表示から撮影終了までプレビューを維持し、3秒カウントダウンと録画中の `REC 残りN秒` を重ねる。4:3 の映像は 960x480 に中央クロップして表示する。
- 写真はカウントダウン中はプレビューだけを流し、シャッター音の後に `ImageReader` へ `TEMPLATE_STILL_CAPTURE` の撮影要求を1回送る。撮影時にカメラを再オープンしない。保存するのはカメラの JPEG そのもの（縮小が必要なときだけ再符号化）で、Muse へ返す画像は応答を小さくするため品質70で再符号化する。
- 動画の録画リクエストは `TEMPLATE_RECORD` を使い、`SCALER_CROP_REGION` をセンサー全面、`CONTROL_VIDEO_STABILIZATION_MODE` を OFF にして画角の拡大を防ぐ。
- 動画はカメラを1回だけ開く。セッションには最初から録画先とプレビューの両方を構成し、カウントダウンと事前確認の間はプレビューだけを流す。`MediaRecorder.start()` の後に録画先を含む repeating request に切り替えるので、録画開始で画角が変わらない。
- `MediaRecorder` は映像だけを録る。Echo Show 5（第2世代）の音声 HAL は、開いたばかりの入力で数秒〜数分過去のキャプチャ時刻を返すことがある。`MediaRecorder` の AudioSource は開始時刻より前の時刻が付いたバッファを捨てるため、音声トラックが0フレームになり `MediaRecorder.stop()` が `-1007` で失敗する（成功するかどうかは、最初のバッファで時刻取得がたまたま失敗するかどうかで決まっていた。Muse 経由か adb 直接かとは無関係）。音声は `AudioRecord`（`VOICE_RECOGNITION`、48kHz モノラル）で読み、サンプル数から時刻を付けて `MediaCodec` で AAC 128kbps に符号化し、録画終了後に `MediaMuxer` で映像と1本の MP4 にまとめる。音声の0秒はカメラが録画先へ出力を始めた時点で、映像の終わりより後の音声は切り捨てる。
- この端末では `adb shell dumpsys media.audio_flinger` が音声 HAL（`android.hardware.audio.service`）をクラッシュさせ、再起動させる。録画の調査には使わない。
- 音声通話中の撮影では、撮影画面を出す前に Muse の返答が閉じて声が0.7秒途切れるまで（最大6秒）待つ。返答の終了も見るのは、ネットワーク経由で届く声が話の途中でも途切れることがあるため。撮影画面が出た時点で Muse はもう話しておらず、カウントダウンはすぐに始まる。
- 音声通話中の撮影では、写真・動画とも、撮影画面を出す直前から完了通知が閉じるまで通話を保留する（`EchoMuseService.holdCallForCapture`）。通話は切らずに、通話マイクの送信と Muse の声を止め、無音タイムアウトも止める（Muse が撮影中や完了通知の上でしゃべったり、録画中の音に返事をしたり、録画に声が入ったりしないように）。保留中に開いていた返答と保留中に始まった返答は、声を最後まで流さずに飛ばし、文字だけ Muse の画面に出す（後から途中で話し出さないように）。撮影結果への Muse のコメントは、保留を解いた後の新しい返答なので普段どおり流れる。完了通知は通話中も出し、閉じた時点で保留を解いてから撮影結果を Muse に返す（結果を先に返すと、通知中に始まった Muse のコメントが保留中の返答として飛ばされるため）。撮影結果へのコメントは Muse の画面に戻ってから流れる。
- 音声あり動画では、録画を始める直前に音声ループを止めてマイクを録画に渡す。録画のマイク音声は別に録るので動画には入る。Muse が動画の依頼で通話を閉じないよう、guide とコマンド説明に「通話中にそのまま呼ぶ」と書く。録画後に通話を自動で再開する仕組みは持たない（再開しても元の会話には戻らないため）。音声ループの一時停止は `EchoMuseService.suspendAudioForCapture` / `resumeAudioAfterCapture` で、入れ子に呼んでも最後の解放で再開する。
- 検証用の一時レシーバーやデバッグコードは、確認後に削除してからビルドし直す。
