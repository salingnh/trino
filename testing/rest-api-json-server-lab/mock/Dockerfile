FROM node:24-alpine
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts && npm cache clean --force && mkdir -p /app/public
USER node
EXPOSE 3000
CMD ["node", "node_modules/json-server/lib/bin.js", "/data/db.json", "--host", "0.0.0.0", "--port", "3000"]
