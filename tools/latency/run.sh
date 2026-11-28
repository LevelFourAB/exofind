#!/usr/bin/env bash
#
# Start a fresh object storage and two nodes over it, run measure.py against
# them, and stop everything again.
#
# The first node is an indexer candidate and receives the writes. The second
# node never writes, so every search on it shows what a node behind a load
# balancer sees. Both nodes use the packaged jar, so build it first:
#
#   mvn package -DskipTests
#   tools/latency/run.sh
#   tools/latency/run.sh --samples 50 --cases reader-token,reader-poll
#
# Arguments go to measure.py. Set EXOFIND_* variables in the environment to
# change a setting on both nodes, for example:
#
#   EXOFIND_INDEXES_COMMIT_MAX_INTERVAL=1s tools/latency/run.sh
#
# The storage runs in a Docker container named exofind-latency-storage on port
# 9100, and the nodes listen on ports 8181 and 8182. Logs and local copies go
# to a temporary directory that the script prints.
#
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd "$here/../.." && pwd)"
jar="$root/target/quarkus-app/quarkus-run.jar"

container=exofind-latency-storage
storage_port=9100
writer_port=8181
reader_port=8182
bucket=latency

if [ ! -f "$jar" ]; then
	echo "No packaged node - run mvn package -DskipTests first" >&2
	exit 1
fi

work="$(mktemp -d "${TMPDIR:-/tmp}/exofind-latency.XXXXXX")"
echo "Logs and local copies: $work"

pids=()

cleanup() {
	for pid in "${pids[@]}"; do
		kill "$pid" 2>/dev/null || true
	done
	for pid in "${pids[@]}"; do
		wait "$pid" 2>/dev/null || true
	done
	docker rm -f "$container" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker rm -f "$container" >/dev/null 2>&1 || true
docker run -d --name "$container" \
	-p "$storage_port:8333" \
	-v "$root/dev/s3-config.json:/etc/seaweedfs/s3-config.json:ro" \
	chrislusf/seaweedfs:4.41 \
	server -dir=/data -s3 -s3.config=/etc/seaweedfs/s3-config.json >/dev/null

# The shell can create the bucket before the S3 gateway answers, so the
# gateway is waited for as well
echo -n "Waiting for storage"
for _ in $(seq 1 60); do
	if docker exec "$container" sh -c "echo 's3.bucket.create -name $bucket' | weed shell" >/dev/null 2>&1 \
		&& [ "$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$storage_port/")" != "000" ]; then
		break
	fi
	echo -n "."
	sleep 1
done
echo

start_node() {
	local name="$1" port="$2" indexer="$3"

	mkdir -p "$work/$name"
	EXOFIND_STORAGE_MODE=object \
	EXOFIND_STORAGE_LOCAL_DIRECTORY="$work/$name/data" \
	EXOFIND_STORAGE_REMOTE_URL="http://localhost:$storage_port" \
	EXOFIND_STORAGE_REMOTE_AUTH=static \
	EXOFIND_STORAGE_REMOTE_ACCESS_KEY=exofind \
	EXOFIND_STORAGE_REMOTE_SECRET_KEY=exofind123 \
	EXOFIND_STORAGE_REMOTE_BUCKET="$bucket" \
	EXOFIND_INDEXER_ENABLED="$indexer" \
	EXOFIND_NODE_ID="$name" \
	EXOFIND_NODE_ADDRESS="http://localhost:$port" \
	EXOFIND_AUTH_MODE=none \
	QUARKUS_HTTP_PORT="$port" \
	java --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED \
		-jar "$jar" >"$work/$name/node.log" 2>&1 &
	pids+=("$!")
}

start_node writer "$writer_port" true
start_node reader "$reader_port" false

for port in "$writer_port" "$reader_port"; do
	echo -n "Waiting for the node on $port"
	ready=false
	for _ in $(seq 1 120); do
		if curl -sf "http://localhost:$port/q/health/ready" >/dev/null 2>&1; then
			ready=true
			break
		fi
		echo -n "."
		sleep 1
	done
	echo
	if [ "$ready" != true ]; then
		echo "The node on $port did not become ready, see the logs in $work" >&2
		exit 1
	fi
done

python3 "$here/measure.py" "http://localhost:$writer_port" "http://localhost:$reader_port" "$@"
