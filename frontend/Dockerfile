# ===================================================================
# 前端镜像（多阶段构建）
#
#   阶段1  builder：Node 构建静态资源（npm ci + vite build，含 vue-tsc 类型检查）
#   阶段2  runtime：Nginx 托管 dist，并反代 /api 到后端容器
#
# 构建：docker compose -f deploy/docker-compose.yml build frontend
# 注意：npm ci 需要 package-lock.json（已入库），保证依赖版本可复现
# ===================================================================
FROM node:22-alpine AS builder
WORKDIR /app

# 先拷依赖清单：源码变动时不必重新安装依赖
COPY package.json package-lock.json ./
# 用国内镜像源加速（内网/海外环境可去掉该参数）
RUN npm ci --registry=https://registry.npmmirror.com

COPY . .
RUN npm run build

FROM nginx:1.27-alpine
# 站点配置：SPA history 回退 + /api 反代
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=builder /app/dist /usr/share/nginx/html

EXPOSE 80

HEALTHCHECK --interval=15s --timeout=5s --start-period=10s --retries=5 \
    CMD wget -q -O /dev/null http://127.0.0.1/ || exit 1

CMD ["nginx", "-g", "daemon off;"]
