#!/bin/sh
set -eu

psql --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" --set=ON_ERROR_STOP=1 \
  --set=app_database_name="$APP_DATABASE_NAME" \
  --set=app_database_user="$APP_DATABASE_USER" \
  --set=app_database_password="$DATABASE_PASSWORD" <<'SQL'
CREATE ROLE :"app_database_user" WITH LOGIN PASSWORD :'app_database_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT;
CREATE DATABASE :"app_database_name" OWNER :"app_database_user";
SQL

psql --username "$POSTGRES_USER" --dbname "$APP_DATABASE_NAME" --set=ON_ERROR_STOP=1 <<'SQL'
CREATE EXTENSION IF NOT EXISTS vector;
SQL
