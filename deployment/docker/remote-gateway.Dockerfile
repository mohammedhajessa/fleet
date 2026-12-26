# Production Remote Gateway runtime image (Wake, Remote Control, and Remote File relay).
# Minimal scratch container running a static CGO_ENABLED=0 Linux/amd64 Go binary
# with built-in TLS /healthz probe, zero shell, zero OS packages, and zero DB credentials.
FROM scratch

ARG GATEWAY_RELEASE_ID
ARG GATEWAY_BINARY_SHA256

LABEL org.opencontainers.image.title="Fleet Platform Remote Gateway" \
      org.opencontainers.image.version="${GATEWAY_RELEASE_ID}" \
      org.fleetplatform.gateway-binary-sha256="${GATEWAY_BINARY_SHA256}"

COPY --chmod=0555 remote-gateway /usr/local/bin/remote-gateway

USER 1000:1000
EXPOSE 8443

HEALTHCHECK --interval=15s --timeout=4s --start-period=5s --retries=4 \
    CMD ["/usr/local/bin/remote-gateway", "-healthcheck"]

ENTRYPOINT ["/usr/local/bin/remote-gateway"]
