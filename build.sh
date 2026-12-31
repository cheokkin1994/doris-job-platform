#!/usr/bin/env bash
# Run as the account that owns the user service. Source updates are manual.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

case "${1:-}" in
  "") ;;
  -h|--help) echo "用法：bash build.sh（本地打包、备份并替换 JAR、重启用户服务）"; exit 0 ;;
  *) echo "未知选项，请运行 bash build.sh --help" >&2; exit 2 ;;
esac

service=doris-job-platform
jar="$HOME/.local/share/doris-job-platform/app.jar"
for tool in node npm mvn jar systemctl; do
  command -v "$tool" >/dev/null || { echo "缺少命令：$tool" >&2; exit 1; }
done
if [[ ! -f "$jar" || ! -w "$(dirname "$jar")" ]]; then
  echo "找不到现有 JAR 或无权更新，请使用部署账号执行：$jar" >&2
  exit 1
fi
exec_start=$(systemctl --user show "$service" -p ExecStart --value)
if [[ "$exec_start " != *"-jar $jar "* ]]; then
  echo "用户服务 $service 启动路径不匹配，请检查 systemctl --user cat $service" >&2
  exit 1
fi

echo "[1/3] 打包本地前端和 Web 服务"
npm --prefix frontend ci --no-audit --no-fund
npm --prefix frontend run build
test -s frontend/dist/index.html
mvn -B -ntp -f backend/pom.xml -pl platform-web -am clean package
if ! jar tf backend/target/app.jar | grep -Fx 'BOOT-INF/classes/static/index.html' >/dev/null; then
  echo "JAR 校验失败或缺少前端首页，停止部署。" >&2
  exit 1
fi

echo "[2/3] 备份并替换 $jar"
backup="$jar.bak.$(date +%Y%m%d-%H%M%S)"
cp -p -- "$jar" "$backup"
echo "旧版备份：$backup"
staged=$(mktemp "$jar.new.XXXXXXXX")
trap 'rm -f -- "$staged"' EXIT
cp -- backend/target/app.jar "$staged"
mv -f -- "$staged" "$jar"

echo "[3/3] 重启用户服务 $service"
if ! systemctl --user restart "$service" || ! systemctl --user is-active --quiet "$service"; then
  echo "重启失败，旧版本保存在 $backup。请检查 journalctl --user -u $service。" >&2
  exit 1
fi
echo "用户服务已启动。"
