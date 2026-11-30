#!/usr/bin/env bash
set -euo pipefail
. tools/linuxfs/debian-image.env
image=public.ecr.aws/docker/library/debian:bullseye
if gh release download "$DEBIAN_IMAGE_TAG" -R "$GITHUB_REPOSITORY" -p "$DEBIAN_IMAGE_ASSET" -O /tmp/debian-image.tar.zst \
   && { [ -z "$DEBIAN_IMAGE_SHA256" ] || echo "$DEBIAN_IMAGE_SHA256  /tmp/debian-image.tar.zst" | sha256sum -c -; }; then
  zstd -dc /tmp/debian-image.tar.zst | docker load
  rm -f /tmp/debian-image.tar.zst
else
  echo "::warning::the hosted Debian image could not be fetched; pulling from the registry instead"
  # The same official image from three registries: ECR Public answered "toomanyrequests: Data limit exceeded" for
  # minutes at a time on 2026-11-30.
  mirrors=("$image" mirror.gcr.io/library/debian:bullseye docker.io/library/debian:bullseye)
  for attempt in 1 2 3 4 5 6; do
    from=${mirrors[$(( (attempt - 1) % ${#mirrors[@]} ))]}
    if docker pull "$from"; then
      [ "$from" = "$image" ] || docker tag "$from" "$image"
      break
    fi
    [ "$attempt" -lt 6 ] || { echo "::error::could not pull debian:bullseye from ${mirrors[*]} after $attempt attempts"; exit 1; }
    echo "pull attempt $attempt ($from) failed; retrying in $((attempt * 10)) s"
    sleep $((attempt * 10))
  done
fi
docker image ls "$image"
