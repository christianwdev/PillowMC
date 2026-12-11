FROM eclipse-temurin:25-jre-noble

RUN apt-get update && apt-get install -y --no-install-recommends \
    python3 \
    time \
    procps \
    libcurl4t64 \
    ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /opt

# Staged locally by run_suite.ps1 (gitignored, never committed to the repo)
COPY assets/calcite-linux-x64.tar.gz /tmp/calcite.tar.gz
RUN mkdir -p /opt/calcite \
    && tar -xzf /tmp/calcite.tar.gz -C /opt/calcite \
    && rm /tmp/calcite.tar.gz \
    && find /opt/calcite -maxdepth 3 -type f -name "calcite" -exec chmod +x {} \;

COPY assets/spigot-pillow.jar /opt/servers/spigot-pillow.jar
COPY assets/spigot-stock.jar /opt/servers/spigot-stock.jar
COPY assets/chunk-bench-plugin.jar /opt/plugins/chunk-bench-plugin.jar
COPY assets/Chunky-Bukkit-1.5.3.jar /opt/plugins/Chunky-Bukkit-1.5.3.jar
COPY run.py /opt/bench/run.py

RUN mkdir -p /work /out
WORKDIR /work

ENTRYPOINT ["python3", "/opt/bench/run.py"]
