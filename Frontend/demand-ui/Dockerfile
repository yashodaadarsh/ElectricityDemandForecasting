FROM node:20-alpine

WORKDIR /app

# Copy package configuration and lock files
COPY package*.json ./

# Install project dependencies
RUN npm ci

# Copy the remaining project source files
COPY . .

# Build the production optimized bundle (dist directory)
RUN npm run build

# Default backend URL environment variable (can be overridden at runtime)
ENV BACKEND_URL=http://localhost:8080

# Expose port 3000 for the Node.js preview server
EXPOSE 3000

# Replace the placeholder in dist/index.html with the actual backend URL at runtime, then start Vite preview on port 3000
CMD ["/bin/sh", "-c", "sed -i 's|__BACKEND_URL__|'\"$BACKEND_URL\"'|g' dist/index.html && npx vite preview --host 0.0.0.0 --port 3000"]
