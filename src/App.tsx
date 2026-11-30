import React, { useState } from 'react';
import { AppRoute } from './types/agent';
import { TradingProvider, useTrading } from './context/TradingContext';
import { AppShell } from './components/TerminalComponents';
import { DashboardScreen } from './screens/DashboardScreen';
import { AnalystScreen } from './screens/AnalystScreen';
import { SettingsScreen } from './screens/SettingsScreen';
import { PositionsAndLogsScreen } from './screens/PositionsAndLogsScreen';
import { WalletScreen } from './screens/WalletScreen';

const SolBotTerminalApp: React.FC = () => {
  const [activeRoute, setActiveRoute] = useState<AppRoute>('dashboard');
  const { dashboardState, configState, feedbackMessage, dismissFeedback } = useTrading();

  return (
    <AppShell
      activeRoute={activeRoute}
      onNavigate={setActiveRoute}
      isEngineRunning={dashboardState.isServiceRunning}
      isLiveMode={configState.isLiveMode}
      activePositionCount={dashboardState.activePositions.length}
      feedbackMessage={feedbackMessage}
      onDismissFeedback={dismissFeedback}
    >
      {activeRoute === 'dashboard' && (
        <DashboardScreen onNavigateToSettings={() => setActiveRoute('settings')} />
      )}
      {activeRoute === 'analyst' && <AnalystScreen />}
      {activeRoute === 'settings' && <SettingsScreen />}
      {activeRoute === 'positions' && <PositionsAndLogsScreen />}
      {activeRoute === 'wallet' && <WalletScreen />}
    </AppShell>
  );
};

export const App: React.FC = () => {
  return (
    <TradingProvider>
      <SolBotTerminalApp />
    </TradingProvider>
  );
};

export default App;
