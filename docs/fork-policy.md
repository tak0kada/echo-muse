# fork 運用ポリシー（echo-muse）

`tak0kada/echo-muse`（本家 `nuitsjp/echo-muse`）のルール。手順は `.agents/skills/fork-upstream-sync/SKILL.md` を使う。

## ブランチ

- `main`: 本家の写し。fork のコミットを入れず、作業や PR の宛先にしない。force push 禁止。
- `dev`: 開発用。すべての変更は `dev` への PR で取り込む。force push 禁止。
- `tak0kada`: 公開用。`main + fork差分1コミット` として `dev` から生成する default ブランチ。直接編集せず、作業起点や PR の宛先にしない。生成時だけ force push を許す。
- 作業ブランチは `origin/dev` から切る: `feat/<topic>`、`fix/<topic>`、並列エージェント用 `agent/<agent名>/<topic>`、同期用 `sync/upstream-<YYYYMMDD>`。
- PR は 1 つにつき 1 トピック。`gh pr create --repo tak0kada/echo-muse --base dev` で宛先と base を明示する。積み重ね PR は作らず、依存変更は親のマージ後に作る。
- 公開済みの作業ブランチは rebase せず、`origin/dev` を merge して更新する。

## 本家同期と公開ブランチ

- 本家の変更は merge で取り込む。同期ブランチで `upstream/main` を `git merge --no-ff` し、競合を解消して `dev` へ PR を出す。
- PR のマージは "Create a merge commit" のみ。squash / rebase マージは本家の系譜を切り、同じ競合を再発させるため使わない。GitHub 設定で無効化できる場合は無効にする。
- 同期 PR には固定した本家コミットの完全 SHA を本文に記録する。
- PR マージ後（同期後を含む）に SKILL の手順で `main` と `tak0kada` を更新する。基準は `merge-base(upstream/main, origin/dev)` を自動計算し、`main` をそのコミットへ fast-forward push、`tak0kada` を `main + fork差分1コミット` として `--force-with-lease` で更新する。
- 同期 PR のレビューは競合解消と本家に取り込まれた fork 機能の削除に焦点を当てる。
- `docs/fork-changes.md` は1機能数行: PR 番号、対象パス、挙動、制限、変更した本家ファイル。コード差分や基準 SHA は書かない。

## レビュー

- `dev` に入れるすべての変更（文書のみの変更を含む）は、実装したエージェントとは別の AI または人のレビューを1回以上受ける。文書のみは観点を絞ってよいが省略しない。
- ローカル commit を作成してから `<base>...<head>` の差分で依頼し、実装者の結論は渡さない。依頼文は依頼者がテンプレートを実値で埋めて PR コメントに投稿する（PR 作成前の場合は作成後に貼る）。レビュアーは読み取り専用（編集・commit・push・switch・reset・rebase をしない）。PR へのレビューコメント投稿は可。
- 指摘は blocker / should / nit、`file:line`、根拠、最小修正案。指摘がなければ残るリスクを書き、最後に Ready / Not ready を明記する。
- レビュー対象の base/head SHA と結果は PR コメントに残す。投稿できない場合（PR 作成前を含む）は端末に出力し、依頼者が PR に貼る。内容変更や競合解消後は変更部分を再レビューする。
- PR 本文に実装担当、レビューコメントにレビュー担当を記録する。AI はツール名・モデル名（分かる場合はバージョンも）、人は名前を書く。
- 利用者の了承後に、最終 head SHA を `--match-head-commit` で指定して "Create a merge commit" でマージする。

依頼テンプレート（`<...>` を置換）:

~~~text
<owner>/<repo> の PR #<番号> を独立レビュアーとしてレビューして。
- base: <base ブランチ> (<base の完全 SHA>) / head: <head の完全 SHA>
- 見るもの: `git diff <base の完全 SHA>...<head の完全 SHA>`（PR は `gh pr diff <番号> --repo <owner>/<repo>` と本文）、`docs/fork-changes.md`、実行した検証コマンドと結果。head SHA が上記と一致することを確認する。
- 観点: 要件、バグ、回帰、秘密情報、壊れた状態のコミット、並列作業への影響
- 規則: 編集・commit・push・switch・reset・rebase はしない。PR へのレビューコメント投稿は可
- 出力: blocker / should / nit（file:line・根拠・最小修正案）、残るリスク、最後に Ready / Not ready
- 記録: 結果は `gh pr comment <番号> --repo <owner>/<repo> --body-file -` で PR に投稿する。投稿できない場合は端末に出力し、依頼者が PR に貼る。確認した base/head SHA とレビュアーのツール名・モデル名（分かる場合はバージョン）を明記する。秘密情報の値は書かず、file:line と種類だけを書く。標準入力が使えない環境では、リポジトリ外の UTF-8 ファイルを `--body-file <file>` で渡す
~~~

## 並列作業と事故防止

- 1 エージェント = 1 worktree = 1 ブランチ。他の worktree・ブランチを触らない。Windows で MSYS2 git と Git for Windows git を同じ worktree で混用しない。
- 共有 worktree で `git add -A` / `commit -a` 禁止。コミット前にステージ内容、秘密情報、予期しないファイル、`git diff --cached --check`、テストを確認し、`--no-verify` を使わない。
- `--force`（lease なし）、`reset --hard`、`branch -D`、`worktree remove/prune`、`clean` は自分の担当範囲だけ。`main` と `dev` は force push しない。
- マージは直列化し、base が古い PR は先に `origin/dev` を merge する。
- GitHub のブランチ保護は使える場合だけ設定する（public なら Free で可、private は有料プランが必要）。private ではブランチ保護に依存せず、この文書とレビューで `main` への force push・`dev` への force push と直接変更を禁止する。使える場合は `main` は force push 禁止、`dev` は PR 必須・force push 禁止にする。
