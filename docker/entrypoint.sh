#!/bin/sh

set -eu

# JDWP is enabled for Docker deployments by default. Set JAVA_DEBUG=false to
# disable it, or JAVA_DEBUG_SUSPEND=y to wait for a debugger before startup.
DEBUG_OPTS=""
if [ "${JAVA_DEBUG:-true}" = "true" ]; then
  DEBUG_OPTS="-agentlib:jdwp=transport=dt_socket,server=y,suspend=${JAVA_DEBUG_SUSPEND:-n},address=*:${JAVA_DEBUG_PORT:-5005}"
fi

# Keep the server as PID 1 so it receives Docker signals directly.
exec java ${JAVA_OPTS:-} ${DEBUG_OPTS} -jar /app/server.jar "$@"
