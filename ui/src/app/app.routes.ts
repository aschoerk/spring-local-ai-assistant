import { Routes } from '@angular/router';

export const routes: Routes = [
  { path: '', pathMatch: 'full', redirectTo: 'settings' },
  {
    path: 'settings',
    loadComponent: () => import('./settings/settings-page').then((m) => m.SettingsPage),
    title: 'Settings · Local AI Assistant',
  },
  {
    path: 'llm-log',
    loadComponent: () => import('./llm-log/llm-log-page').then((m) => m.LlmLogPage),
    title: 'LLM communication log · Local AI Assistant',
  },
  { path: '**', redirectTo: 'settings' },
];
