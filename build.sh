#!/usr/bin/env bash
# Build a clean snapshot without switching branches or touching the running service.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

case "${1:-}" in
  ""|--local) ;;
  -h|--help) echo "用法：bash build.sh [--local]（默认构建 origin/master，--local 构建本地 HEAD）"; exit 0 ;;
  *) echo "未知选项，请运行 bash build.sh --help" >&2; exit 2 ;;
esac

for tool in git tar node npm mvn; do
  command -v "$tool" >/dev/null || { echo "缺少命令：$tool" >&2; exit 1; }
done
node -e 'const [major,minor] = process.versions.node.split(".").map(Number)
  if (major < 22 || (major === 22 && minor < 12)) {
    console.error("请使用 Node.js 22.12 或更高版本"); process.exit(1)
  }'

if [[ ${1:-} == --local ]]; then
  ref=HEAD
else
  echo "[1/4] 获取 origin/master"
  git fetch --no-tags origin refs/heads/master
  ref=FETCH_HEAD
fi
commit=$(git rev-parse --verify "$ref^{commit}")
echo "构建提交：${commit}（不含未提交修改）"

out="$PWD/backend/target"
mkdir -p "$out"
work=$(mktemp -d "$out/.build.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
trap 'exit 130' INT TERM
git archive "$commit" frontend backend | tar -x -C "$work"
(
  cd "$work"
  echo "[2/4] 安装依赖并打包前端"
  npm --prefix frontend ci --no-audit --no-fund
  npm --prefix frontend run build
  test -s frontend/dist/index.html
  echo "[3/4] 运行 Web 后端测试并打包"
  mvn -B -ntp -f backend/pom.xml -pl platform-web -am clean package
  test -s backend/target/app.jar
)

echo "[4/4] 更新构建产物"
if [[ -f "$out/app.jar" ]]; then
  cp -p "$out/app.jar" "$work/previous.jar"
  mv -f "$work/previous.jar" "$out/app.jar.bak"
fi
mv -f "$work/backend/target/app.jar" "$out/app.jar"
echo "打包成功：$out/app.jar"
echo "未重启服务。"
