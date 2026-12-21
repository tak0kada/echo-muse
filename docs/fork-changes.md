# Echo Muse fork 変更情報

基準: 本家 `nuitsjp/echo-muse` の `main`。基準コミットは `git merge-base origin/main origin/dev` で確認する。

## 独自変更

- 運用基盤（初期整備）: `AGENTS.md`、`.gitattributes`、`docs/fork-policy.md`、`docs/fork-changes.md`、`.agents/skills/fork-upstream-sync/SKILL.md`。fork のブランチ運用、レビュー、本家同期の手順を定義。制限なし。
- 端末コマンド共通基盤（PR #2）: `app/src/main/java/jp/nuits/echomuse/device/`、`docs/device-commands.md`、`.agents/skills/fork-device-commands/SKILL.md`。端末コマンド登録・実行基盤、`CommandScope`、通知画面と読み上げ、ペアリング所有者確認を追加。制限: 個別コマンドは後続 PR。シェル、任意の画面操作、無音撮影、解錠は対象外。変更した本家ファイル: `app/src/main/java/jp/nuits/echomuse/service/EchoMuseService.kt`、`app/src/main/AndroidManifest.xml`、`.gitignore`、`docs/muse-protocol-scope.md`、`.agents/skills/muse-upstream-sync/SKILL.md`。
- カメラ撮影（PR #5）: `app/src/main/java/jp/nuits/echomuse/device/CameraModule.kt`、`CameraSession.kt`、`CameraOptions.kt`、`CapturePreview.kt`、`ClipAudio.kt`、`NoticeActivity.kt`、`NoticeShown.kt`、`docs/device-commands.md`。`camera.snapshot`（ライブプレビューと3秒カウントダウン、640x480 以下の JPEG、`Pictures/EchoMuse` に保存、暗い場合は照度センサーで部屋の暗さとシャッター閉の可能性を区別）と `camera.clip`（ライブプレビューと3秒カウントダウン、録画中の赤丸と `REC 残りN秒`、1〜10秒、音声あり既定、音声は AudioRecord + AAC で録って映像と MediaMuxer で合成、事前フレームでシャッター閉を拒否、`Movies/EchoMuse` に保存、先頭フレームのサムネイル JPEG を返却）を追加。制限: 明示依頼時のみ、撮影前から終了までの通知とシャッター/開始停止音必須、通知を閉じる・ペアリング解除・カメラ切断で中止、最新20枚・5本まで自動保持、無音・連続録画なし。通話中はそのまま録画し、録画中だけ音声ループ・通話マイク送信・Muse の音声再生を保留（動画の音声は録る）。LineageOS のシャッター開閉でシステムカメラが起動するため、無効化手順を文書化。変更した本家ファイル: `app/src/main/AndroidManifest.xml`、`app/src/main/java/jp/nuits/echomuse/protocol/CallSilenceTimer.kt`、`app/src/main/java/jp/nuits/echomuse/protocol/RealtimeVoiceCall.kt`、`app/src/main/java/jp/nuits/echomuse/service/EchoMuseService.kt`、`app/src/test/java/jp/nuits/echomuse/protocol/CallSilenceTimerTest.kt`。
- 端末コマンド（未マージ）: アラーム、画面、音量/状態、アプリ操作を `dev` にマージした PR から順に追記する。SwitchBot と Nature Remo は直接実装せず、Home Assistant または外部ハブ経由を別途検討する。
