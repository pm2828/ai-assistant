# syntax=docker/dockerfile:1
#
# Stage 1 - build: Node 22 (Vite 7 needs >= 22.12) installs the locked
# dependencies and produces the static bundle in /app/dist.
FROM node:22-alpine AS build
WORKDIR /app

# Copy manifests first so the npm layer is cached until dependencies change.
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund

COPY . .

# Vite inlines VITE_* at build time. "/" makes the Axios client call the API
# with same-origin relative URLs (/api/...), which nginx below proxies to the
# backend service. Pass --build-arg VITE_API_BASE_URL=http://host:8080 to call
# a backend directly instead (the backend CORS list must allow the origin).
ARG VITE_API_BASE_URL=/
ENV VITE_API_BASE_URL=$VITE_API_BASE_URL
RUN npm run build

# Stage 2 - runtime: nginx serves the static files and reverse-proxies /api/.
FROM nginx:1.27-alpine AS runtime
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
