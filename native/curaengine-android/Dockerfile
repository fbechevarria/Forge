# Dockerized Android NDK cross-compiler for CuraEngine (arm64-v8a)
# Produces: android/app/src/main/jniLibs/arm64-v8a/libcuraengine.so
FROM ubuntu:24.04

ENV DEBIAN_FRONTEND=noninteractive
ENV NDK_VERSION=r28c
ENV ANDROID_NDK_HOME=/opt/android-ndk-${NDK_VERSION}

RUN apt-get update && apt-get install -y --no-install-recommends \
    build-essential \
    ca-certificates \
    cmake \
    curl \
    git \
    ninja-build \
    python3 \
    unzip \
    && rm -rf /var/lib/apt/lists/*

# Install Android NDK
RUN curl -fsSL "https://dl.google.com/android/repository/android-ndk-${NDK_VERSION}-linux.zip" -o /tmp/ndk.zip \
    && unzip -q /tmp/ndk.zip -d /opt \
    && rm /tmp/ndk.zip

WORKDIR /build

# 1. Build Clipper (polyclipping) for Android arm64-v8a
RUN git clone --depth 1 --branch 4.13.1 https://github.com/Ultimaker/CuraEngine.git /build/CuraEngine \
    && git clone --depth 1 https://github.com/Tencent/rapidjson.git /build/rapidjson \
    && git clone --depth 1 https://github.com/nothings/stb.git /build/stb

COPY build_inside_docker.sh /build/build_inside_docker.sh
RUN chmod +x /build/build_inside_docker.sh

ENTRYPOINT ["/build/build_inside_docker.sh"]

