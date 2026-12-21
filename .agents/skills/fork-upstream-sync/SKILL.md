---
name: fork-upstream-sync
description: 【fork 独自】本家 nuitsjp/echo-muse の更新を tak0kada/echo-muse に取り込む。公式 Gadget SDK への追随には使わない。
---

# 本家の更新の取り込み（echo-muse）

fork 独自スキル。公式 Gadget SDK には本家の `muse-upstream-sync` を使う。方針は `docs/fork-policy.md`。
各 bash ブロックは `set -euo pipefail` を有効にして実行し、失敗したら後続へ進まない。新規リポジトリでは先に `git push origin origin/main:refs/heads/dev` で `dev` を作る。

## 手順

1. 作業ツリーが clean であることと、他エージェントの worktree・ブランチを確認する。使用中のものには触れない。
2. 本家の対象を固定し、同期ブランチで merge する。競合は下記の方針で解消する。本家に取り込まれた fork 機能は削除する。

   ~~~bash
   set -euo pipefail
   git fetch upstream; git fetch origin
   test -z "$(git status --porcelain)"
   new_upstream=$(git rev-parse upstream/main)
   git merge-base --is-ancestor origin/main "$new_upstream"
   git merge-base --is-ancestor "$new_upstream" origin/dev && { echo "取り込み済み"; exit 0; }
   branch="sync/upstream-$(date +%Y%m%d)"
   git switch --no-track -c "$branch" origin/dev
   if ! git merge --no-ff "$new_upstream"; then
     if [ -n "$(git diff --name-only --diff-filter=U)" ]; then echo "競合あり。解消して明示パスで git add"
     else echo "merge に失敗しました" >&2; exit 1; fi
   fi
   ~~~

3. 競合がある場合は解消し、変更したファイルを明示パスで `git add` してから実行する（競合が無ければ merge 済み）。検証とステージ確認の後、同期ブランチを push し、`dev` 宛てに PR を作る。秘密情報や意図しないファイルが無いことを確認する。

   ~~~bash
   set -euo pipefail
   branch=$(git branch --show-current)
   test -z "$(git diff --name-only --diff-filter=U)"
   if git rev-parse -q --verify MERGE_HEAD >/dev/null; then
     git diff --cached --name-status
     git diff --cached
     git diff --cached --check
     git commit --no-edit
   fi
   new_upstream=$(git merge-base upstream/main HEAD)
   ./gradlew testDebugUnitTest assembleDebug
   test -z "$(git status --porcelain)"
   git show --check --stat --oneline HEAD
   git push -u origin "$branch"
   gh pr create --repo tak0kada/echo-muse --base dev \
     --title "sync: 本家 $new_upstream を取り込む" \
     --body "本家の固定 SHA: $new_upstream / 実装: <ツール名 バージョン / モデル名>"
   ~~~

4. 実装したエージェントとは別の AI または人にレビューを依頼し、依頼文を PR コメントに投稿する（依頼文と記録方法は `docs/fork-policy.md`）。結果も PR コメントに残す。PR 本文に実装担当、レビューコメントにレビュー担当（ツール名・モデル名、分かる場合はバージョン）を記録する。内容変更や競合解消後は、新しい head SHA で変更部分の再レビューを受け、結果を同様に残す。利用者の了承後、"Create a merge commit" で `dev` にマージする。

   ~~~bash
   gh pr merge <PR番号> --repo tak0kada/echo-muse --merge --match-head-commit <承認したhead SHA>
   ~~~

5. マージ後（通常の PR マージ後も同じ）、`main` と `tak0kada` をまとめて更新する。本家の基準は自動計算する。

   ~~~bash
   set -euo pipefail
   git fetch upstream; git fetch origin
   base=$(git merge-base upstream/main origin/dev)
   git push origin "$base":refs/heads/main
   commit=$(git commit-tree "origin/dev^{tree}" -p "$base" \
     -m "https://github.com/tak0kada/echo-muse/blob/tak0kada/docs/fork-changes.md")
   test "$(git rev-parse "$commit^{tree}")" = "$(git rev-parse "origin/dev^{tree}")"
   old_pub=$(git rev-parse -q --verify refs/remotes/origin/tak0kada || true)
   if [ -n "$old_pub" ]; then
     git push --force-with-lease="refs/heads/tak0kada:$old_pub" origin "$commit:refs/heads/tak0kada"
   else
     git push origin "$commit:refs/heads/tak0kada"
   fi
   ~~~

## echo-muse 特有の競合・変更方針

- 本家の変更を土台にし、fork の変更を載せ直す。片側を丸ごと採用しない。
- `EchoMuseService.kt` は本家の条件や所有者確認を fork にも反映（端末コマンドのマージ後）。競合がなくても命令実行、ウェイクワード検出、初期化の周辺は差分を読む。
- `AndroidManifest.xml` と `.gitignore` は両方の追加を残す。本家が同じ機能を実装したら、本家に寄せて fork 側を削除する案を先に検討する。
- 公開コマンドの範囲は、マージ後に有効になる `docs/device-commands.md` を優先する。
- fork 専用ファイルを優先する。コードは `app/src/main/java/jp/nuits/echomuse/device/`、文書は `docs/` の新規ファイル、スキルは `fork-` で始まるフォルダ。本家ファイルは呼び出しの数行にとどめ、整形・並べ替え・言い換えをしない。本家への PR や Issue は出さない。
