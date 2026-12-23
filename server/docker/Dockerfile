# OCI image of the taskplan server (file backend). Built by `make image` from the build context server/target,
# which holds the repackaged server jar. Runs as a non-root user; the file backend stores under /data.
#
#   podman run -p 8080:8080 -v taskplan-data:/data <image>
#
# Base image: JRE 25 on Ubuntu (bash is available for the healthcheck below).
FROM eclipse-temurin:25-jre

ARG TASKPLAN_UID=10001
ARG TASKPLAN_GID=10001

RUN groupadd --gid ${TASKPLAN_GID} taskplan \
 && useradd --uid ${TASKPLAN_UID} --gid taskplan --home-dir /app --no-create-home --shell /usr/sbin/nologin taskplan \
 && mkdir -p /app /data \
 && chown taskplan:taskplan /data

COPY --chown=root:root taskplan-server.jar /app/taskplan-server.jar

ENV TASKPLAN_DATA_DIR=/data \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"

WORKDIR /app
USER ${TASKPLAN_UID}:${TASKPLAN_GID}

EXPOSE 8080
VOLUME ["/data"]

# Health via the public actuator endpoint, probed with bash's /dev/tcp (no curl in the image).
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET /actuator/health HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3 && head -n 1 <&3 | grep -q " 200 "' || exit 1

ENTRYPOINT ["java", "-jar", "/app/taskplan-server.jar"]
