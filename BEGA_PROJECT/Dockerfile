# Stage 1: Build - 빌드 전용 환경
FROM eclipse-temurin:21-jdk-jammy AS builder

WORKDIR /build

COPY gradlew gradlew.bat ./
COPY gradle gradle
COPY build.gradle settings.gradle ./

# [수정된 부분] gradlew 파일의 줄 끝 문자를 Windows(CRLF)에서 Linux(LF)로 변환합니다.
# apt-get을 통한 dos2unix 설치 대신 기본 설치된 sed를 사용하여 빌드 속도를 대폭 개선합니다.
RUN sed -i 's/\r$//' gradlew

RUN chmod +x gradlew

# 소스 코드를 복사하기 전에 의존성을 먼저 다운로드하여 Docker 캐시 효율을 높입니다.
# --configuration annotationProcessor: Spring Boot configuration processor 등 어노테이션 프로세서 포함
# build.gradle이 변경되지 않으면 이 단계는 캐시된 레이어를 사용합니다.
RUN ./gradlew dependencies --configuration annotationProcessor || true
RUN ./gradlew dependencies

COPY src src

# 1GB RAM 서버에서 Gradle 데몬이 스왑을 과도하게 사용하지 않도록 힙을 제한합니다.
# -Xmx400m: 컴파일에 충분한 상한 / --no-daemon: 데몬 오버헤드 제거
ENV GRADLE_OPTS="-Xmx400m -Xms64m -XX:+UseSerialGC -Dfile.encoding=UTF-8"
RUN ./gradlew clean build -x test --no-daemon

# Copy only a single bootable jar produced by Spring Boot and ensure deterministic output.
RUN jar_file="$(ls /build/build/libs | grep -v 'plain\.jar' | grep '\.jar$' | head -n 1)" && \
    cp "/build/build/libs/${jar_file}" /build/app.jar

# Stage 2: Runtime - 실행 전용 환경
FROM eclipse-temurin:21-jre-jammy

WORKDIR /app

# 빌더 스테이지에서 빌드된 JAR 파일만 복사합니다.
COPY --from=builder /build/app.jar app.jar

# 보안 강화를 위해 non-root 사용자를 생성하고 해당 사용자로 애플리케이션을 실행합니다.
RUN useradd -m -u 1000 appuser && \
    mkdir -p /app/logs && \
    chown -R appuser:appuser /app

USER appuser

EXPOSE 8080

# 컨테이너 실행 시 JAR 파일을 실행합니다.
# Oracle Cloud Free Tier 1GB RAM 기준 최적값:
#   전체 메모리 956MB 중 JVM(힙+논힙), postgres, caddy, AI 챗봇 등을 고려해 380m으로 제한
#   -Xms150m: 초기 힙을 작게 시작해 부팅 시 스왑 방지
#   SerialGC: 1 OCPU + 380m 소형 힙에서 G1 의 Remembered Set/리전 관리 네이티브 오버헤드(약 30~50MB)를 피한다.
#             STW 시간이 늘 수 있으므로 배포 후 p95 응답 지연을 확인한다 (문제가 있으면 UseG1GC 로 되돌린다).
#   MaxMetaspaceSize=256m: 실제 사용량 ~150-180m 이므로 여유를 두되 무제한 증가는 막는다.
#   ReservedCodeCacheSize=64m: JIT 코드 캐시 상한 (기본 240m 예약).
# 배포 환경에서 JAVA_OPTS 환경변수로 덮어쓸 수 있다 (예: ARM 24GB 이전 시 이미지 재빌드 없이 조정).
# -XX:+ExitOnOutOfMemoryError: OOM 후 좀비 상태로 남지 않고 종료해 restart: unless-stopped 로 복구시킨다.
ENV JAVA_OPTS="-server \
  -XX:+UseSerialGC \
  -Xmx380m -Xms150m \
  -XX:MaxMetaspaceSize=256m \
  -XX:ReservedCodeCacheSize=64m \
  -XX:+ExitOnOutOfMemoryError"

# exec 로 java 를 PID 1 로 두어 SIGTERM 이 JVM 에 직접 전달된다.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
