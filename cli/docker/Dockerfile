# OCI image of the taskplan runner. Built by `make image-runner` from the build context cli/target, which holds the
# portable CLI jar. Extend it with the toolchains and agent commands your tasks need.
#
# Base image: JRE 25 on Ubuntu (bash and setsid are used by the shell executor, git by workspace provisioning).
FROM eclipse-temurin:25-jre

ARG TASKPLAN_UID=10001
ARG TASKPLAN_GID=10001

# tini reaps the processes that task runs leave behind.
RUN apt-get update \
 && apt-get install -y --no-install-recommends git openssh-client tini ca-certificates \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd --gid ${TASKPLAN_GID} taskplan \
 && useradd --uid ${TASKPLAN_UID} --gid taskplan --home-dir /var/lib/taskplan/home --no-create-home --shell /bin/bash taskplan \
 && mkdir -p /app /var/lib/taskplan/home \
 && chown -R taskplan:taskplan /var/lib/taskplan \
 && printf '#!/bin/sh\nexec java -XX:TieredStopAtLevel=1 -jar /app/taskplan.jar "$@"\n' > /usr/local/bin/taskplan \
 && chmod 0755 /usr/local/bin/taskplan

COPY --chown=root:root taskplan.jar /app/taskplan.jar

WORKDIR /var/lib/taskplan
USER ${TASKPLAN_UID}:${TASKPLAN_GID}

ENTRYPOINT ["/usr/bin/tini", "--", "taskplan"]
