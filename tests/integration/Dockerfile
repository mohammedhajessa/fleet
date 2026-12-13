# Package a separately built and verified Linux/amd64 Fleet lab executable.
FROM node@sha256:49f7adaf9f1574bc45c20ea317139b39a59d7e758d0e93745e112fd85cb42623
ARG FLEET_REVISION
ARG FLEET_BINARY_SHA256
LABEL org.opencontainers.image.revision=$FLEET_REVISION \
      org.fleetplatform.validation.binary-sha256=$FLEET_BINARY_SHA256
COPY --chmod=0555 fleet /usr/local/bin/fleet
USER 1000:1000
WORKDIR /tmp
ENTRYPOINT ["/usr/local/bin/fleet"]
