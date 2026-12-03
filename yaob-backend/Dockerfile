# =====================================================
# 妖币交易系统 V3.0 - 多阶段 Dockerfile
# Stage 1: Maven 编译
# Stage 2: JRE 21 运行
# =====================================================

# ---- Stage 1: Build ----
FROM maven:3.9-eclipse-temurin-21 AS builder

# 构建期可选代理。
# 国内机房直连 repo.maven.apache.org 会长时间挂起（实测 30 分钟无进展），
# 通过 --build-arg MAVEN_PROXY_HOST=host.docker.internal 走宿主机代理即可。
# 不传则保持原行为（境外构建机或已配镜像加速时不需要）。
ARG MAVEN_PROXY_HOST=""
ARG MAVEN_PROXY_PORT="10809"

WORKDIR /build

# 把代理参数落到文件里，避免在两个 RUN 中重复拼装
RUN if [ -n "$MAVEN_PROXY_HOST" ]; then \
      printf '%s' "-Dhttp.proxyHost=$MAVEN_PROXY_HOST -Dhttp.proxyPort=$MAVEN_PROXY_PORT -Dhttps.proxyHost=$MAVEN_PROXY_HOST -Dhttps.proxyPort=$MAVEN_PROXY_PORT -Dhttp.nonProxyHosts=" > /build/.mvn-proxy; \
    else \
      : > /build/.mvn-proxy; \
    fi

# 先复制 pom.xml 加速依赖下载
COPY pom.xml .
RUN mvn $(cat /build/.mvn-proxy) dependency:go-offline -B

# 复制源码并编译
COPY src ./src
RUN mvn $(cat /build/.mvn-proxy) clean package -DskipTests -B

# ---- Stage 2: Runtime ----
FROM eclipse-temurin:21-jre

WORKDIR /app

COPY --from=builder /build/target/yaob-backend-3.1.0.jar app.jar

ENV JAVA_OPTS="-Xms256m -Xmx512m"
ENV SPRING_PROFILES_ACTIVE=prod

EXPOSE 8100

ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar app.jar"]
