# The till for Compose (M1): build the page, then serve it with nginx, which also holds the API key
# (ADR 0027). Build context: merchant-demo/till.
FROM node:22-alpine AS build
WORKDIR /app
RUN corepack enable
COPY package.json pnpm-lock.yaml ./
RUN pnpm install --frozen-lockfile
COPY . .
RUN pnpm build

FROM nginx:1.29-alpine
COPY nginx.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /app/dist /usr/share/nginx/html
ENV PROCESSOR_URL=http://processor:8082 \
    MERCHANT_API_KEY=sk_dev_coffee_corner_change_me
EXPOSE 80
