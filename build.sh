#!/usr/bin/env bash
# Run from the local checkout on a Linux host with the documented systemd service.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

case "${1:-}" in
  "") ;;
  -h|--help) echo "用法：bash build.sh（本地打包、替换 JAR、重启 systemd 服务）"; exit 0 ;;
  *) echo "未知选项，请运行 bash build.sh --help" >&2; exit 2 ;;
esac

service=doris-job-platform.service
jar=/opt/doris-job-platform/app.jar
admin=()
if (( EUID != 0 )); then admin=(sudo); fi
for tool in node npm mvn systemctl "${admin[@]}"; do
  command -v "$tool" >/dev/null || { echo "缺少命令：$tool" >&2; exit 1; }
done
if [[ ! -f "$jar" ]] || ! systemctl show "$service" -p ExecStart --value | grep -Fq -- "-jar $jar "; then
  echo "请先核对 $service 的启动配置和 $jar 路径。" >&2
  exit 1
fi

echo "[1/3] 打包本地前端和 Web 服务"
npm --prefix frontend ci --no-audit --no-fund
npm --prefix frontend run build
test -s frontend/dist/index.html
mvn -B -ntp -f backend/pom.xml -pl platform-web -am clean package
test -s backend/target/app.jar

echo "[2/3] 备份并替换 $jar"
"${admin[@]}" cp -p -- "$jar" "$jar.bak"
"${admin[@]}" install -o root -g root -m 644 backend/target/app.jar "$jar.new"
"${admin[@]}" mv -f -- "$jar.new" "$jar"

echo "[3/3] 重启 $service"
if ! "${admin[@]}" systemctl restart "$service" || ! systemctl is-active --quiet "$service"; then
  echo "重启失败。旧版本保存在 $jar.bak，请检查 journalctl -u $service。" >&2
  exit 1
fi
echo "systemd 服务已启动。"
