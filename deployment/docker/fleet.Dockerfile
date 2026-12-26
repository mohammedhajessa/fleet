# Production Fleet Platform runtime image (official Fleet v4.96.0 + isolated custom modules).
# Packages a separately built, digest-verified Linux/amd64 Fleet executable (CGO_ENABLED=1)
# and a zero-dependency static HTTPS /healthz probe.
ARG FLEET_BASE_IMAGE=node@sha256:49f7adaf9f1574bc45c20ea317139b39a59d7e758d0e93745e112fd85cb42623
FROM ${FLEET_BASE_IMAGE}

ARG FLEET_REVISION
ARG FLEET_RELEASE_ID
ARG FLEET_BINARY_SHA256
ARG FLEET_HEALTHCHECK_SHA256

LABEL org.opencontainers.image.title="Fleet Platform" \
      org.opencontainers.image.revision="${FLEET_REVISION}" \
      org.opencontainers.image.version="${FLEET_RELEASE_ID}" \
      org.fleetplatform.fleet-binary-sha256="${FLEET_BINARY_SHA256}" \
      org.fleetplatform.healthcheck-sha256="${FLEET_HEALTHCHECK_SHA256}"

RUN mkdir -p /var/lib/fleet-dpc-apps /opt/fleet/tls \
    && chown -R 1000:1000 /var/lib/fleet-dpc-apps /opt/fleet

COPY --chmod=0555 fleet /usr/local/bin/fleet
COPY --chmod=0555 fleet-healthcheck /usr/local/bin/fleet-healthcheck

USER 1000:1000
WORKDIR /tmp
EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=5 \
    CMD ["/usr/local/bin/fleet-healthcheck"]

ENTRYPOINT ["/usr/local/bin/fleet"]
