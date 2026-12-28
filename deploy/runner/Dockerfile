FROM python:3.14-slim-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends nftables util-linux \
    && rm -rf /var/lib/apt/lists/*
COPY runner.py egress.nft /opt/lite/
ENTRYPOINT ["/bin/sh", "-ec", "nft -f /opt/lite/egress.nft && exec setpriv --bounding-set=-net_admin,-setpcap --no-new-privs python3 -I -S -B /opt/lite/runner.py"]
