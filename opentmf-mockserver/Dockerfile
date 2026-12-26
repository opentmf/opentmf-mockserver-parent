# syntax=docker/dockerfile:1.7
FROM eclipse-temurin:17-jre-noble
# CVE-2026-150246 (shadow-utils): the base image still ships login and passwd without the fix.
# Remove the --only-upgrade line once eclipse-temurin:17-jre-noble carries it.
RUN apt-get update && \
    apt-get install -y --only-upgrade login passwd && \
    apt-get install -y tini curl jq && \
    rm -rf /var/lib/apt/lists/* && \
    groupadd -r mockserver && \
    useradd -r -g mockserver -M -N -s /usr/sbin/nologin mockserver

WORKDIR /opt/mockserver
RUN mkdir -p /opt/mockserver /config \
 && chown -R mockserver:mockserver /opt/mockserver /config

USER mockserver

COPY --chown=mockserver:mockserver target/opentmf-mockserver-*.jar /opt/mockserver/opentmf-mockserver.jar
COPY --chown=mockserver:mockserver target/libs/ /opt/mockserver/libs/

COPY --chown=mockserver:mockserver docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh
RUN chmod +x /usr/local/bin/docker-entrypoint.sh

ENV SERVER_PORT=1080 \
    DEBUG_PORT=5005
EXPOSE 1080 \
       5005

HEALTHCHECK --interval=10s --timeout=3s --start-period=5s --retries=5 \
  CMD ["sh","-c","curl -fsS -X PUT http://127.0.0.1:${SERVER_PORT}/mockserver/status >/dev/null || exit 1"]

ENV JVM_OPTS="-Dfile.encoding=UTF-8 -Dmockserver.logLevel=WARN"
ENV DEBUG_OPTS="-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:${DEBUG_PORT}"

ENTRYPOINT ["/usr/bin/tini","-g","--","/usr/local/bin/docker-entrypoint.sh"]
