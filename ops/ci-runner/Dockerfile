# Stand Self-Hosted Linux CI Runner Image (Plan A · M1)
# Pre-baked toolchain & caches for zero runtime GitHub/DockerHub downloads.
# Build from repo root:
#   docker build -f ops/ci-runner/Dockerfile -t stand-ci-runner:20261210 .

FROM eclipse-temurin:23-jdk AS jdk23
FROM eclipse-temurin:21-jdk AS jdk21

FROM ubuntu:24.04

ARG DEBIAN_FRONTEND=noninteractive
ARG NODE_VERSION=20.20.2
ARG SBT_VERSION=1.10.10
ARG OPENSPEC_VERSION=2.0.0
ARG OPENSPEC_SHA256=de16fddbce121ee176e74c963a31dc723e851629a3b89a78bd16e360d34dcf4c
ARG PLAYWRIGHT_VERSION=1.62.0
ARG RUNNER_VERSION=2.338.2

# 1. Switch Ubuntu apt to Tsinghua TUNA mirror for fast, reliable builds
RUN sed -i 's|http://archive.ubuntu.com/ubuntu/|http://mirrors.tuna.tsinghua.edu.cn/ubuntu/|g; s|http://security.ubuntu.com/ubuntu/|http://mirrors.tuna.tsinghua.edu.cn/ubuntu/|g' /etc/apt/sources.list.d/ubuntu.sources \
  && apt-get update \
  && apt-get install -y --no-install-recommends \
    ca-certificates \
    curl \
    git \
    gnupg \
    iproute2 \
    jq \
    libicu74 \
    lsof \
    musl-tools \
    openssh-client \
    procps \
    python3 \
    python3-pip \
    ripgrep \
    sudo \
    tar \
    unzip \
    xz-utils \
  && rm -rf /var/lib/apt/lists/*

# 2. Docker CLI (DooD via host /var/run/docker.sock) from TUNA docker-ce mirror
RUN install -m 0755 -d /etc/apt/keyrings \
  && curl -fsSL https://mirrors.tuna.tsinghua.edu.cn/docker-ce/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc \
  && chmod a+r /etc/apt/keyrings/docker.asc \
  && echo "deb [arch=amd64 signed-by=/etc/apt/keyrings/docker.asc] https://mirrors.tuna.tsinghua.edu.cn/docker-ce/linux/ubuntu noble stable" > /etc/apt/sources.list.d/docker.list \
  && apt-get update \
  && apt-get install -y --no-install-recommends docker-ce-cli \
  && rm -rf /var/lib/apt/lists/*

# 3. Temurin 23 (default) + Temurin 21 + GitHub Actions _tool cache layout
COPY --from=jdk23 /opt/java/openjdk /opt/java/temurin-23
COPY --from=jdk21 /opt/java/openjdk /opt/java/temurin-21

ENV JAVA_HOME=/opt/java/temurin-23
ENV LANG=C.UTF-8
ENV LC_ALL=C.UTF-8
ENV RUNNER_TOOL_CACHE=/opt/hostedtoolcache
ENV NPM_CONFIG_REGISTRY=https://registry.npmmirror.com
ENV PATH="/opt/java/temurin-23/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

RUN mkdir -p "${RUNNER_TOOL_CACHE}/Java_Temurin-Hotspot_jdk" \
  && for dir in /opt/java/temurin-23 /opt/java/temurin-21; do \
       ver="$(grep -E '^JAVA_VERSION=' "${dir}/release" | cut -d'"' -f2)"; \
       mkdir -p "${RUNNER_TOOL_CACHE}/Java_Temurin-Hotspot_jdk/${ver}-7"; \
       ln -s "${dir}" "${RUNNER_TOOL_CACHE}/Java_Temurin-Hotspot_jdk/${ver}-7/x64"; \
       touch "${RUNNER_TOOL_CACHE}/Java_Temurin-Hotspot_jdk/${ver}-7/x64.complete"; \
     done \
  && ln -sf /opt/java/temurin-23/bin/java /usr/local/bin/java \
  && ln -sf /opt/java/temurin-23/bin/javac /usr/local/bin/javac \
  && ln -sf /opt/java/temurin-23/bin/jar /usr/local/bin/jar

# 4. Node 20 (TUNA mirror) + _tool cache layout + npmmirror registry
RUN mkdir -p "${RUNNER_TOOL_CACHE}/node/${NODE_VERSION}" \
  && curl -fsSL "https://mirrors.tuna.tsinghua.edu.cn/nodejs-release/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-x64.tar.xz" -o /tmp/node.tar.xz \
  && tar -xJf /tmp/node.tar.xz -C /tmp \
  && mv "/tmp/node-v${NODE_VERSION}-linux-x64" "${RUNNER_TOOL_CACHE}/node/${NODE_VERSION}/x64" \
  && touch "${RUNNER_TOOL_CACHE}/node/${NODE_VERSION}/x64.complete" \
  && ln -sf "${RUNNER_TOOL_CACHE}/node/${NODE_VERSION}/x64/bin/node" /usr/local/bin/node \
  && ln -sf "${RUNNER_TOOL_CACHE}/node/${NODE_VERSION}/x64/bin/npm" /usr/local/bin/npm \
  && ln -sf "${RUNNER_TOOL_CACHE}/node/${NODE_VERSION}/x64/bin/npx" /usr/local/bin/npx \
  && rm -f /tmp/node.tar.xz \
  && printf 'registry=https://registry.npmmirror.com\n' > /etc/npmrc

# 5. Python PyYAML exact pin (6.0.2)
RUN pip3 install --no-cache-dir --break-system-packages --index-url https://pypi.tuna.tsinghua.edu.cn/simple "PyYAML==6.0.2"

# 6. sbt-launch 1.10.10 (Aliyun Maven)
RUN mkdir -p /opt/sbt \
  && curl -fsSL "https://maven.aliyun.com/repository/central/org/scala-sbt/sbt-launch/${SBT_VERSION}/sbt-launch-${SBT_VERSION}.jar" -o /opt/sbt/sbt-launch.jar \
  && printf '#!/usr/bin/env bash\nexec java ${SBT_OPTS:--Xms512m -Xmx3g -XX:MaxMetaspaceSize=2g} -XX:+UseParallelGC -XX:+ExitOnOutOfMemoryError -jar /opt/sbt/sbt-launch.jar "$@"\n' > /usr/local/bin/sbt \
  && chmod +x /usr/local/bin/sbt

# 7. OpenSpec CLI (pinned 2.0.0 + SHA-256 verified)
RUN (curl -fsSL "https://ghfast.top/https://github.com/Fission-AI/OpenSpec/releases/download/v${OPENSPEC_VERSION}/openspec-linux-x64.tar.gz" -o /tmp/openspec.tar.gz \
  || curl -fsSL "https://gh-proxy.com/https://github.com/Fission-AI/OpenSpec/releases/download/v${OPENSPEC_VERSION}/openspec-linux-x64.tar.gz" -o /tmp/openspec.tar.gz) \
  && echo "${OPENSPEC_SHA256}  /tmp/openspec.tar.gz" | sha256sum -c - \
  && tar -xzf /tmp/openspec.tar.gz -C /usr/local/bin openspec \
  && chmod +x /usr/local/bin/openspec \
  && rm -f /tmp/openspec.tar.gz \
  && openspec --version

# 8. Playwright 1.62.0 (chromium + webkit + OS deps) via npmmirror
ENV PLAYWRIGHT_BROWSERS_PATH=/opt/pw-browsers
ENV PLAYWRIGHT_DOWNLOAD_HOST=https://npmmirror.com/mirrors/playwright
RUN mkdir -p /opt/pw-1.62.0 "${PLAYWRIGHT_BROWSERS_PATH}" \
  && cd /opt/pw-1.62.0 \
  && npm init -y >/dev/null 2>&1 \
  && npm install --no-save --no-package-lock "@playwright/test@${PLAYWRIGHT_VERSION}" \
  && npx playwright install --with-deps chromium webkit \
  && chmod -R a+rX "${PLAYWRIGHT_BROWSERS_PATH}" /opt/pw-1.62.0 \
  && rm -rf /root/.npm

# 8b. Rust toolchain (stable + clippy + x86_64-unknown-linux-musl) via TUNA mirror
ENV RUSTUP_HOME=/opt/rust/rustup
ENV CARGO_HOME=/opt/rust/cargo
ENV PATH="/opt/rust/cargo/bin:${PATH}"
RUN mkdir -p "${RUSTUP_HOME}" "${CARGO_HOME}" \
  && RUSTUP_DIST_SERVER=https://mirrors.tuna.tsinghua.edu.cn/rustup \
     RUSTUP_UPDATE_ROOT=https://mirrors.tuna.tsinghua.edu.cn/rustup/rustup \
     curl -fsSL https://mirrors.tuna.tsinghua.edu.cn/rustup/rustup/dist/x86_64-unknown-linux-musl/rustup-init -o /tmp/rustup-init \
  && chmod +x /tmp/rustup-init \
  && RUSTUP_DIST_SERVER=https://mirrors.tuna.tsinghua.edu.cn/rustup \
     RUSTUP_UPDATE_ROOT=https://mirrors.tuna.tsinghua.edu.cn/rustup/rustup \
     /tmp/rustup-init -y --no-modify-path --profile minimal --default-toolchain stable \
  && rm -f /tmp/rustup-init \
  && rustup component add clippy \
  && rustup target add x86_64-unknown-linux-musl \
  && printf '[source.crates-io]\nreplace-with = "tuna"\n[source.tuna]\nregistry = "sparse+https://mirrors.tuna.tsinghua.edu.cn/crates.io-index/"\n' > "${CARGO_HOME}/config.toml" \
  && rustc --version && cargo --version

# 9. GitHub Actions Runner (pinned version, auto-update disabled at config time)
RUN mkdir -p /opt/actions-runner \
  && (curl -fsSL "https://ghfast.top/https://github.com/actions/runner/releases/download/v${RUNNER_VERSION}/actions-runner-linux-x64-${RUNNER_VERSION}.tar.gz" -o /tmp/runner.tar.gz \
      || curl -fsSL "https://gh-proxy.com/https://github.com/actions/runner/releases/download/v${RUNNER_VERSION}/actions-runner-linux-x64-${RUNNER_VERSION}.tar.gz" -o /tmp/runner.tar.gz) \
  && tar -xzf /tmp/runner.tar.gz -C /opt/actions-runner \
  && rm -f /tmp/runner.tar.gz \
  && /opt/actions-runner/bin/installdependencies.sh || true

# 10. Pre-bake 7 Actions packages via codeload.github.com
RUN mkdir -p /opt/actions-cache/_actions \
  && for spec in \
       "actions/checkout/v4" \
       "actions/setup-java/v4" \
       "actions/setup-node/v4" \
       "actions/upload-artifact/v4" \
       "actions/download-artifact/v4" \
       "sbt/setup-sbt/v1" \
       "softprops/action-gh-release/v2"; do \
       owner="${spec%%/*}"; rest="${spec#*/}"; repo="${rest%%/*}"; ref="${rest#*/}"; \
       dest="/opt/actions-cache/_actions/${owner}/${repo}/${ref}"; \
       mkdir -p "${dest}"; \
       curl -fsSL "https://codeload.github.com/${owner}/${repo}/tar.gz/${ref}" | tar -xz --strip-components=1 -C "${dest}"; \
       echo "Pre-baked action: ${spec}"; \
     done

# 11. Git insteadOf ssh.github.com:443 + SSH known_hosts (zero credentials in image)
RUN git config --system url."ssh://git@ssh.github.com:443/MashiroKai/".insteadOf "https://github.com/MashiroKai/" \
  && git config --system --add safe.directory "*" \
  && mkdir -p /etc/ssh/ssh_config.d \
  && printf 'Host ssh.github.com\n  HostName ssh.github.com\n  Port 443\n  User git\n  StrictHostKeyChecking accept-new\n' > /etc/ssh/ssh_config.d/github-443.conf \
  && ssh-keyscan -p 443 ssh.github.com >> /etc/ssh/ssh_known_hosts 2>/dev/null || true

# 12. Create non-root runner user
RUN useradd -m -s /bin/bash runner \
  && echo "runner ALL=(ALL) NOPASSWD:ALL" > /etc/sudoers.d/runner \
  && chmod 0440 /etc/sudoers.d/runner \
  && chown -R runner:runner /opt/actions-runner /opt/rust

# 13. Pre-warm Coursier & sbt caches for Stand
COPY --chown=runner:runner build.sbt brand.conf VERSION .sbtopts .scalafmt.conf .scalafix.conf /tmp/sbt-warmup/
COPY --chown=runner:runner project /tmp/sbt-warmup/project
RUN su - runner -c 'cd /tmp/sbt-warmup \
  && export COURSIER_REPOSITORIES="ivy2Local|https://maven.aliyun.com/repository/public|https://repo1.maven.org/maven2" \
  && export SBT_OPTS="-Xms512m -Xmx3g -XX:MaxMetaspaceSize=2g" \
  && sbt "update" "Test/update"' \
  && rm -rf /tmp/sbt-warmup

COPY --chmod=0755 ops/ci-runner/entrypoint.sh /usr/local/bin/entrypoint.sh

ENV RUNNER_ALLOW_RUNASROOT=0
WORKDIR /opt/actions-runner
ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
