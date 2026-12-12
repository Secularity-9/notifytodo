#!/usr/bin/env bash
# 一键把本仓库推送到 GitHub。前提：已安装 GitHub CLI 并登录（gh auth login）。
set -e
cd "$(dirname "$0")"

REPO_NAME="notifytodo"
OWNER="Secularity-9"          # 你的 GitHub 用户名
COLLAB_EMAIL="3133207074@qq.com"

echo "== 1. 创建公开仓库 =="
gh repo create "$REPO_NAME" --public \
  --description "通知待办管家：把手机通知自动变成待办和日程（Android 原生版，Windows/Linux 规划中）" \
  --source=. --remote=origin --push

echo "== 2. 确认双作者提交已推送 =="
git log --format='%h | %an <%ae> | %s' -5

echo "== 3. 添加协作者（把 GitHub 用户名替换后执行）=="
echo "gh api -X PUT repos/$OWNER/$REPO_NAME/collaborators/{对方GitHub用户名} -f permission=push"
echo ""
echo "完成。仓库地址：https://github.com/$OWNER/$REPO_NAME"
