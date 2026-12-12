---
name: docker-compose-production
description: Build and operate the platform with Docker Compose, pinned images, persistent data, health checks, and secure runtime configuration.
---
# Docker Compose Production

Use for Dockerfiles, Compose services, images, volumes, or runtime configuration.

1. Confirm process architecture before creating a container or Dockerfile.
2. Use official prebuilt images for standard infrastructure such as MySQL and Redis.
3. Build custom images only for application code that needs customization.
4. Pin versions and preferably digests; never use `latest` in production.
5. Use multi-stage builds where suitable and minimal runtime images.
6. Use non-root runtime users where compatible.
7. Add health checks, restart policy, resource limits, and graceful shutdown.
8. Use persistent named volumes or explicit host paths.
9. Keep production data outside Git.
10. Keep secrets out of committed Compose files.
11. Do not publish MySQL/Redis publicly.
12. Do not add Nginx, reverse proxy, or external network configuration.
13. Validate Compose before deployment.
14. Never run destructive volume commands.

Image policy: Fleet is custom-built from pinned official source; Remote Gateway is custom-built; Custom Backend image exists only if a separate process is selected; Worker reuses a backend image if supported; MySQL/Redis use pinned official images; DPC is an APK.

**Output:** service map, image provenance/digests, volume map, port requirements, health checks, and risks.
