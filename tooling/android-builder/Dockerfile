# syntax=docker/dockerfile:1@sha256:572cebbc2b15e6f84c077742952674889cb63cd5e9b80abdffcbe587b6f19183
FROM gradle:9.9.2-jdk17@sha256:d66c9f700fc22daad6c5f1f03e34c5e46e7ae95f575e8ae26e08a6939963ae04
USER root
SHELL ["/bin/bash", "-o", "pipefail", "-c"]
ARG ACCEPT_ANDROID_SDK_LICENSES=no
ENV ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk
ENV GRADLE_USER_HOME=/cache PYTHONDONTWRITEBYTECODE=1
# The caller must deliberately accept Google's SDK terms before an image is built.
RUN test "$ACCEPT_ANDROID_SDK_LICENSES" = yes || { echo 'Explicit Android SDK license acceptance required.' >&2; exit 1; }
RUN --mount=type=tmpfs,target=/tmp --mount=type=tmpfs,target=/var/lib/apt/lists --mount=type=tmpfs,target=/var/cache/apt \
    --mount=type=bind,source=resolute-packages.lock,target=/run/resolute-packages.lock \
    set -eu; export LC_ALL=C DEBIAN_FRONTEND=noninteractive; \
    packages=$(grep -v '^#' /run/resolute-packages.lock); test -n "$packages"; \
    for spec in $packages; do \
        installed=$(dpkg-query -W -f='${Version}' "${spec%%=*}" 2>/dev/null || true); \
        if [ -n "$installed" ] && dpkg --compare-versions "$installed" gt "${spec#*=}"; then \
            echo "Refusing to downgrade ${spec%%=*} from $installed to ${spec#*=}" >&2; exit 1; \
        fi; \
    done; \
    dpkg-query -W -f='${Package}=${Version}\n' > /tmp/before; \
    apt-get -o APT::Update::Error-Mode=any -o Acquire::Retries=2 update; \
    apt-get install -y --no-remove --no-install-recommends $packages; \
    dpkg-query -W -f='${Package}=${Version}\n' > /tmp/after; \
    awk 'FILENAME!=ARGV[3] {known[$0]=1; next} !($0 in known) {print "Unreviewed dependency: " $0; failed=1} END {exit failed}' \
        /tmp/before /run/resolute-packages.lock /tmp/after; \
    for spec in $packages; do test "$(dpkg-query -W -f='${Version}' "${spec%%=*}")" = "${spec#*=}"; done; \
    test -z "$(dpkg --audit)"
# Do not use sdkmanager: its remote manifest fetch may be blocked even when
# Google's alternate artifact download endpoint is reachable. These are the
# official API-34 platform and the security-updated AGP's required Build Tools.
COPY install_sdk.py platform-package.xml build-tools-package.xml android-sdk-license.txt LICENSE_SOURCE.txt /opt/sdk-bootstrap/
RUN python3 /opt/sdk-bootstrap/install_sdk.py --accept-sdk-licenses
ENTRYPOINT []
CMD ["gradle", "--version"]
