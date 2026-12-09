FROM node:26-alpine@sha256:469b7af34ee71964fd8bcf403bde015ef30415eda968e1f64ae6038c39a66c28

LABEL org.opencontainers.image.title="Blaze Frontend"
LABEL org.opencontainers.image.description="Frontend of the Blaze FHIR® Server"
LABEL org.opencontainers.image.url="https://blaze-server.org"
LABEL org.opencontainers.image.documentation="https://blaze-server.org"
LABEL org.opencontainers.image.source="https://github.com/samply/blaze"
LABEL org.opencontainers.image.licenses="Apache-2.0"

RUN npm r -g npm

COPY build /app

WORKDIR /app
USER 1001

CMD ["node", "."]
