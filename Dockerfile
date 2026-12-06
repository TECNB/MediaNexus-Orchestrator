FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app

COPY pom.xml .
RUN mvn -q -DskipTests dependency:go-offline

COPY src ./src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:17-jre
ARG TARGETARCH
# 官方版本与校验和：https://download.mypikpak.com/cli/release/v0.6.0/checksums.txt
RUN case "$TARGETARCH" in \
        arm64) pikpak_sha256=3c1edae39d884eeb67a8a9a8cddd6687632c8c898cae8151cd0ffcb9affd52fb ;; \
        amd64) pikpak_sha256=59fcbf237bb6523d96a1470a703ae55a2ec97adbd7ec7fc04b99a20112597495 ;; \
        *) echo "Unsupported PikPak CLI architecture: $TARGETARCH" >&2; exit 1 ;; \
    esac \
    && sed -i 's|http://archive.ubuntu.com|https://archive.ubuntu.com|g; s|http://security.ubuntu.com|https://security.ubuntu.com|g' /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o Acquire::Retries=2 -o Acquire::https::Timeout=30 update \
    && apt-get -o Acquire::Retries=2 -o Acquire::https::Timeout=30 install -y --no-install-recommends libarchive-tools ca-certificates curl \
    && mkdir -p /opt/pikpak \
    && curl --fail --show-error --location --retry 2 --connect-timeout 30 --max-time 300 \
        "https://download.mypikpak.com/cli/release/v0.6.0/pikpak_linux_${TARGETARCH}" -o /opt/pikpak/pikpak \
    && echo "$pikpak_sha256  /opt/pikpak/pikpak" | sha256sum --check --strict \
    && chmod 0555 /opt/pikpak/pikpak \
    && apt-get purge -y --auto-remove curl \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app

ENV TZ=Asia/Shanghai
COPY --from=build /app/target/*.jar /app/medianexus-orchestrator.jar

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/medianexus-orchestrator.jar"]

