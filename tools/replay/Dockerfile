# The box the replay runs shell commands in: Debian trixie, like the app's own root, with the tools the tasks use.
# Built once with `python3 tools/replay/replay.py build-image`; it needs the network only while it is built.
FROM debian:trixie-slim

RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        bash ca-certificates coreutils findutils grep sed gawk diffutils git jq nodejs python3 python3-pytest \
    && rm -rf /var/lib/apt/lists/*

# Commands run as the host user (docker run --user), in /workspace, with no network and a read-only system.
WORKDIR /workspace
