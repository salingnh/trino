FROM python:3.13-alpine
WORKDIR /app
COPY server.py ./
USER 1000:1000
EXPOSE 3000
CMD ["python", "-u", "server.py", "--database", "/data/large.sqlite"]
