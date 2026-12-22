import { Routes } from '@angular/router';

export const routes: Routes = [
  {
    path: '',
    pathMatch: 'full',
    loadComponent: () => import('./chat/chat-page').then((m) => m.ChatPage),
    title: 'Local AI Assistant',
  },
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
  {
    path: 'changes',
    loadComponent: () => import('./changes/changes-page').then((m) => m.ChangesPage),
    title: 'File changes · Local AI Assistant',
  },
  {
    path: 'shell-test',
    loadComponent: () => import('./shell-test/shell-test-page').then((m) => m.ShellTestPage),
    title: 'Shell tool test · Local AI Assistant',
  },
  { path: '**', redirectTo: '' },
];
