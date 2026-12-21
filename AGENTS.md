# AGENTS.md

このリポジトリは `tak0kada/echo-muse`（本家 `nuitsjp/echo-muse` の fork）です。変更前に次を読んでください。

- `docs/fork-policy.md`: ブランチ、本家同期、公開ブランチ生成、レビュー、並列作業のルール。
- `.agents/skills/fork-upstream-sync/SKILL.md`: 本家同期の手順と echo-muse 固有の競合方針。
- `docs/fork-changes.md`: fork 独自変更の一覧。
- `docs/device-commands.md`: 端末コマンド（`dev` にマージ済みの場合）。
- `.agents/skills/fork-device-commands/SKILL.md`: 端末コマンドを追加・変更するときのスキル（`dev` にマージ済みの場合）。

ブランチ: `main`=本家の写し、`dev`=開発用（PR の宛先）、`tak0kada`=公開用の「本家 + 1コミット」（default）。
作業ブランチは `origin/dev` から切る。`dev` に入るすべての変更は、実装したエージェントとは別の AI または人のレビューを受ける。
1 エージェントにつき 1 worktree と 1 ブランチを使い、ほかの worktree やブランチに触れない。
