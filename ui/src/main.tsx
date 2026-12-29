import React from 'react';
import ReactDOM from 'react-dom/client';
import { GgpAuthProvider } from '@ggp/ui';
import '@ggp/ui/styles/tokens.css';
import './styles.css';
import { App } from './App';

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <GgpAuthProvider apiBaseUrl="">
      <App />
    </GgpAuthProvider>
  </React.StrictMode>
);
