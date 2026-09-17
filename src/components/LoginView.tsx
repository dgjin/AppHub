import React, { useState, useSyncExternalStore } from 'react';
import { Lock, User, ShieldCheck, RefreshCw, AlertTriangle, LogIn, ServerCrash } from 'lucide-react';
import { describeError } from '../api/client';
import { getSessionSnapshot, loadSession, login, subscribeSession } from '../api/session';

/**
 * Sign-in gate for the /api/v1 session. Shows the real server answer for bad
 * credentials, rate limiting and network failures, and explains when a session
 * expired instead of silently reloading the app.
 */
export const LoginView: React.FC = () => {
  const session = useSyncExternalStore(subscribeSession, getSessionSnapshot);
  const [username, setUsername] = useState<string>('');
  const [password, setPassword] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [isSubmitting, setIsSubmitting] = useState<boolean>(false);
  const [isRetrying, setIsRetrying] = useState<boolean>(false);

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (isSubmitting) {
      return;
    }
    setIsSubmitting(true);
    setErrorMessage(null);
    try {
      await login(username.trim(), password);
    } catch (error) {
      setErrorMessage(describeError(error));
    } finally {
      setIsSubmitting(false);
    }
  };

  const handleRetry = async () => {
    setIsRetrying(true);
    setErrorMessage(null);
    try {
      await loadSession();
    } finally {
      setIsRetrying(false);
    }
  };

  const unavailable = session.status === 'unavailable';

  return (
    <div className="min-h-screen bg-slate-950 text-slate-100 flex items-center justify-center px-4 font-sans">
      <div className="w-full max-w-md space-y-5">
        <div className="flex items-center gap-3 justify-center">
          <div className="p-2.5 bg-gradient-to-br from-indigo-500 to-purple-600 rounded-xl text-white shadow-lg shadow-indigo-500/20">
            <ShieldCheck className="w-6 h-6" />
          </div>
          <div>
            <h1 className="text-xl font-bold text-white tracking-tight">AppHub</h1>
            <p className="text-[11px] text-slate-400 font-mono">本地账户登录 · 会话置于服务端</p>
          </div>
        </div>

        {session.status === 'expired' && session.message && (
          <div className="p-3 bg-amber-950/50 border border-amber-500/40 rounded-xl text-xs text-amber-200 flex items-start gap-2">
            <AlertTriangle className="w-4 h-4 text-amber-400 shrink-0 mt-0.5" />
            <span>{session.message}</span>
          </div>
        )}

        {unavailable && (
          <div className="space-y-3">
            <div className="p-3 bg-red-950/60 border border-red-500/40 rounded-xl text-xs text-red-300 flex items-start gap-2">
              <ServerCrash className="w-4 h-4 text-red-400 shrink-0 mt-0.5" />
              <span>{session.message || '无法连接后端服务。'}</span>
            </div>
            <button
              type="button"
              onClick={handleRetry}
              disabled={isRetrying}
              className="w-full py-2.5 bg-slate-800 hover:bg-slate-700 disabled:opacity-50 text-slate-200 rounded-xl text-xs font-semibold flex items-center justify-center gap-2"
            >
              <RefreshCw className={`w-4 h-4 ${isRetrying ? 'animate-spin' : ''}`} />
              <span>重新连接</span>
            </button>
          </div>
        )}

        {!unavailable && (
          <form
            onSubmit={handleSubmit}
            className="bg-slate-900 border border-slate-800 rounded-2xl p-6 space-y-4 shadow-2xl"
          >
            <div className="space-y-1.5">
              <label className="text-xs font-mono text-slate-400">用户名</label>
              <div className="flex items-center gap-2 bg-slate-950 border border-slate-700 rounded-xl px-3">
                <User className="w-4 h-4 text-slate-500" />
                <input
                  type="text"
                  value={username}
                  autoComplete="username"
                  onChange={(event) => setUsername(event.target.value)}
                  className="flex-1 bg-transparent py-2.5 text-xs text-white focus:outline-none font-mono"
                  placeholder="本地账户"
                />
              </div>
            </div>

            <div className="space-y-1.5">
              <label className="text-xs font-mono text-slate-400">密码</label>
              <div className="flex items-center gap-2 bg-slate-950 border border-slate-700 rounded-xl px-3">
                <Lock className="w-4 h-4 text-slate-500" />
                <input
                  type="password"
                  value={password}
                  autoComplete="current-password"
                  onChange={(event) => setPassword(event.target.value)}
                  className="flex-1 bg-transparent py-2.5 text-xs text-white focus:outline-none font-mono"
                  placeholder="••••••••"
                />
              </div>
            </div>

            {errorMessage && (
              <div className="p-3 bg-red-950/60 border border-red-500/40 rounded-xl text-xs text-red-300 flex items-start gap-2">
                <AlertTriangle className="w-4 h-4 text-red-400 shrink-0 mt-0.5" />
                <span>{errorMessage}</span>
              </div>
            )}

            <button
              type="submit"
              disabled={isSubmitting || username.trim() === '' || password === ''}
              className="w-full py-2.5 bg-gradient-to-r from-indigo-600 to-purple-600 hover:from-indigo-500 hover:to-purple-500 disabled:opacity-50 text-white rounded-xl text-xs font-semibold flex items-center justify-center gap-2 transition-all"
            >
              {isSubmitting ? <RefreshCw className="w-4 h-4 animate-spin" /> : <LogIn className="w-4 h-4" />}
              <span>{isSubmitting ? '正在登录...' : '登录'}</span>
            </button>

            <p className="text-[11px] text-slate-500 leading-relaxed">
              登录失败不会区分账户是否存在；连续失败会被限流（429）。写入操作会携带 CSRF 令牌。
            </p>
          </form>
        )}

        <p className="text-center text-[11px] text-slate-600 font-mono">
          API: 同源 /api/v1（开发环境由 Vite 代理到 127.0.0.1:8081）
        </p>
      </div>
    </div>
  );
};
