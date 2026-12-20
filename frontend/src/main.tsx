import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import './styles/tokens.css';
import './styles/app.css';
import { App } from './App';
import { installDemoFetchInterceptor, isDemoMode } from './api/demoMock';

if (isDemoMode()) {
  installDemoFetchInterceptor();
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
