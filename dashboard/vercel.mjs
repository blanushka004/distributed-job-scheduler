const backendOrigin = process.env.BACKEND_ORIGIN;
const rewrites = [{ source: '/runs/:path*', destination: '/index.html' }];

if (backendOrigin) {
  const backend = new URL(backendOrigin);
  if (backend.protocol !== 'https:' || backend.username || backend.password
      || backend.pathname !== '/' || backend.search || backend.hash) {
    throw new Error('BACKEND_ORIGIN must be an HTTPS origin without credentials or a path.');
  }
  rewrites.unshift({
    source: '/api/:path*',
    destination: `${backend.origin}/api/:path*`
  });
}

export const config = { framework: 'vite', rewrites };
