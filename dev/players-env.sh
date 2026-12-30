# Source before running the local tools to use dedicated volumes and loopback ports.
export COMPOSE_PROJECT_NAME=on-players54
export ON_LOCAL_PG_PORT=35432
export ON_LOCAL_REDIS_PORT=36379
export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:${ON_LOCAL_PG_PORT}/on_local"
export SPRING_DATA_REDIS_HOST=127.0.0.1
export SPRING_DATA_REDIS_PORT="${ON_LOCAL_REDIS_PORT}"
