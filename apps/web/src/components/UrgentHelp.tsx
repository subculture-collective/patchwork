import { useLocale } from '../i18n';

const lines = ['911', '988', '211'] as const;

/** National phone lines for needs a directory cannot meet in time. */
export function UrgentHelp() {
    const { t } = useLocale();
    return (
        <aside className='mh-urgent-help' aria-label={t('urgentHelp.heading')}>
            <p className='mh-urgent-help__heading'>{t('urgentHelp.heading')}</p>
            <ul>
                {lines.map(number => (
                    <li key={number}>
                        <a href={`tel:${number}`} aria-label={t('urgentHelp.call', { number })}>{number}</a>
                        <span>{t(`urgentHelp.${number}`)}</span>
                    </li>
                ))}
            </ul>
        </aside>
    );
}
