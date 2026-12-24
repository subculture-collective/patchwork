// Throwaway: mounts the real exchange component for issue #251.
import { createRoot } from 'react-dom/client';
import { ExactLocationExchange } from './features/exact-location-exchange';
import './i18n';

const connectionId = new URLSearchParams(location.search).get('connectionId')!;
createRoot(document.getElementById('root')!).render(
    <ExactLocationExchange connectionId={connectionId} />,
);
