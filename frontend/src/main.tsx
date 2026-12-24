import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import './styles/tokens.css';
import './styles/app.css';
import { App } from './App';
import { isDemoMode } from './api/env';

async function bootstrap() {
  if (isDemoMode()) {
    const { installDemoFetchInterceptor } = await import('./api/demoMock');
    installDemoFetchInterceptor();
  }

  createRoot(document.getElementById('root')!).render(
    <StrictMode>
      <App />
    </StrictMode>,
  );
}

bootstrap();
