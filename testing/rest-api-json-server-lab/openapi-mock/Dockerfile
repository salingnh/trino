ARG MOCK_BASE_IMAGE=python:3.13-alpine
FROM ${MOCK_BASE_IMAGE}
WORKDIR /app
COPY server.py openapi.json data.json ./
USER 1000:1000
EXPOSE 3000
CMD ["python", "-u", "server.py"]
