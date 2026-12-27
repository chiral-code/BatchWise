# BatchWise server: multi-arch (amd64/arm64) image for NAS, Pi or VPS.
FROM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY . .
# The wrapper gives up after 10 seconds of silence, too short for a slow connection: wait longer and try three times.
RUN sed -i 's/^networkTimeout=.*/networkTimeout=300000/' gradle/wrapper/gradle-wrapper.properties
RUN for i in 1 2 3; do \
        ./gradlew :server:installDist --no-daemon -q \
            -Dorg.gradle.internal.http.socketTimeout=300000 \
            -Dorg.gradle.internal.http.connectionTimeout=300000 && exit 0; \
        sleep 15; \
    done; exit 1

FROM eclipse-temurin:17-jre
RUN useradd --system --uid 10001 batchwise && mkdir /data && chown batchwise /data
COPY --from=build /src/server/build/install/batchwise-server /opt/batchwise
USER batchwise
# All mutable state (household data, tokens, audit log, photos, foods.sqlite) lives under /data.
ENV BATCHWISE_DATA_DIR=/data \
    BATCHWISE_PORT=8484
EXPOSE 8484
VOLUME /data
# No curl in the image: the server can check itself.
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD ["/opt/batchwise/bin/batchwise-server", "health"]
# The start script execs java, so SIGTERM from `docker stop` reaches the server and it shuts down cleanly.
STOPSIGNAL SIGTERM
ENTRYPOINT ["/opt/batchwise/bin/batchwise-server"]
CMD ["serve"]
