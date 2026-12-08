FROM python:3.12-slim

COPY --from=ghcr.io/astral-sh/uv:0.11.7 /uv /bin/uv
WORKDIR /app
ENV UV_LINK_MODE=copy
COPY server/pyproject.toml server/uv.lock ./
RUN uv sync --locked --no-dev --no-install-project
COPY server/orchestra ./orchestra
COPY contracts/fabric ./contracts/fabric
ENV FABRIC_CONTRACTS=/app/contracts/fabric
COPY contracts/product-release.json ./contracts/product-release.json
ENV ORCHESTRA_RELEASE_MANIFEST=/app/contracts/product-release.json
ARG ORCHESTRA_BUILD_SHA
ENV ORCHESTRA_BUILD_SHA=$ORCHESTRA_BUILD_SHA
LABEL org.opencontainers.image.revision=$ORCHESTRA_BUILD_SHA
EXPOSE 8174
CMD ["/app/.venv/bin/uvicorn", "orchestra.api:create_app", "--factory", "--host", "0.0.0.0", "--port", "8174"]
