ARG MOCK_BASE_IMAGE=python:3.13-slim
FROM ${MOCK_BASE_IMAGE}
WORKDIR /app
COPY server.py openapi.json ./
USER 1000:1000
EXPOSE 3000
CMD ["python", "-u", "server.py"]
