# Echo Muse fork 変更情報

基準: 本家 `nuitsjp/echo-muse` の `main`。基準コミットは `git merge-base origin/main origin/dev` で確認する。

## 独自変更

- 運用基盤（初期整備）: `AGENTS.md`、`.gitattributes`、`docs/fork-policy.md`、`docs/fork-changes.md`、`.agents/skills/fork-upstream-sync/SKILL.md`。fork のブランチ運用、レビュー、本家同期の手順を定義。制限なし。
- 端末コマンド共通基盤（PR #2）: `app/src/main/java/jp/nuits/echomuse/device/`、`docs/device-commands.md`、`.agents/skills/fork-device-commands/SKILL.md`。端末コマンド登録・実行基盤、`CommandScope`、通知画面と読み上げ、ペアリング所有者確認を追加。制限: 個別コマンドは後続 PR。シェル、任意の画面操作、無音撮影、解錠は対象外。変更した本家ファイル: `app/src/main/java/jp/nuits/echomuse/service/EchoMuseService.kt`、`app/src/main/AndroidManifest.xml`、`.gitignore`、`docs/muse-protocol-scope.md`、`.agents/skills/muse-upstream-sync/SKILL.md`。
- 未使用ヘルパー削除（PR #7）: `app/src/main/java/jp/nuits/echomuse/device/IntegrationSecrets.kt`、`app/src/test/java/jp/nuits/echomuse/device/FakeCloud.kt`、`.gitignore` の `integrations.json` を削除。`fork-device-commands` スキルから `FakeCloud` と `integrations.json` の案内を削除。制限なし。変更した本家ファイル: `.gitignore`（PR #2 の追加を取り消し）。
- 端末コマンド（未マージ）: アラーム、画面、音量/状態、カメラ、アプリ操作を `dev` にマージした PR から順に追記する。SwitchBot と Nature Remo は直接実装せず、Home Assistant または外部ハブ経由を別途検討する。
