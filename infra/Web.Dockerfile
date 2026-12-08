FROM node:24-alpine AS build
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ ./
COPY contracts/product-release.json /contracts/product-release.json
ARG ORCHESTRA_BUILD_SHA
ARG ORCHESTRA_WEB_ENV=development
ENV VITE_BUILD_SHA=$ORCHESTRA_BUILD_SHA
ENV VITE_APP_ENV=$ORCHESTRA_WEB_ENV
RUN npm run build

FROM caddy:2-alpine
ARG ORCHESTRA_BUILD_SHA
LABEL org.opencontainers.image.revision=$ORCHESTRA_BUILD_SHA
COPY infra/Caddyfile /etc/caddy/Caddyfile
COPY --from=build /web/dist /srv
