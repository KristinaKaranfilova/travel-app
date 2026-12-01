import { useEffect, useState } from 'react'
import { getPlaceDetails } from '../api.js'
import { TextSkeleton } from './Skeletons.jsx'
import { FadeImg } from './ui.jsx'
import { FOOD_ICONS, ITEM_LABELS, formatTime } from '../labels.js'

/** Линкови за отворање на местото во надворешна мапа (и навигација до него). */
function MapLinks({ lat, lon }) {
  // По координати (не по име), за да се отвори точно ова место, а не друго со исто име
  const osm = `https://www.openstreetmap.org/?mlat=${lat}&mlon=${lon}#map=18/${lat}/${lon}`
  const google = `https://www.google.com/maps/search/?api=1&query=${lat},${lon}`
  return (
    <div className="map-links small">
      <a href={osm} target="_blank" rel="noreferrer">🗺️ OpenStreetMap ↗</a>
      <a href={google} target="_blank" rel="noreferrer">📍 Google Maps ↗</a>
    </div>
  )
}

/**
 * Детали за ресторан/кафуле од планот. Овие места ретко имаат Wikipedia статија,
 * па наместо опис се прикажуваат оброкот, времето, работното време и линкови до мапа.
 */
export function FoodDetailsCard({ item, dayNumber, onClose }) {
  return (
    <article className="place-details food-details" key={item.name}>
      <div className="food-banner" aria-hidden="true">{FOOD_ICONS[item.type] || '🍽️'}</div>
      <button type="button" className="place-close" onClick={onClose} aria-label="Затвори">×</button>
      <div className="place-details-body">
        <h3>{item.name}</h3>
        <span className="muted small">
          Ден {dayNumber} · {ITEM_LABELS[item.type]}
          {item.start && ` · ${formatTime(item.start)}–${formatTime(item.end)}`}
        </span>
        {item.openingHours
          ? <p>🕘 Работно време: {item.openingHours}</p>
          : <p className="muted small">Работното време не е наведено во OpenStreetMap.</p>}
        <MapLinks lat={item.lat} lon={item.lon} />
      </div>
    </article>
  )
}

/** Слика, краток опис и извор за избраното место. */
export default function PlaceDetailsCard({ place, subtitle, onClose }) {
  const [result, setResult] = useState({ key: null, details: null, failed: false })
  const [attempt, setAttempt] = useState(0) // „Обиди се повторно“ го зголемува и повторува барањето
  const key = `${place.wikidataId || place.name}|${place.lat}|${place.lon}|${attempt}`

  useEffect(() => {
    let cancelled = false
    getPlaceDetails(place)
      .then((details) => !cancelled && setResult({ key, details, failed: false }))
      .catch(() => !cancelled && setResult({ key, details: null, failed: true }))
    return () => {
      cancelled = true // корисникот кликнал на друго место пред да стигне одговорот
    }
    // key ги опфаќа сите податоци за местото
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key])

  const loading = result.key !== key
  const details = loading ? null : result.details
  const image = place.imageUrl || details?.imageUrl

  return (
    <article className="place-details" key={place.name}>
      {image ? (
        <FadeImg src={image} alt={place.name} className="place-photo" />
      ) : (
        loading && <div className="skeleton place-photo" />
      )}
      <button type="button" className="place-close" onClick={onClose} aria-label="Затвори">×</button>
      <div className="place-details-body">
        <h3>{place.name}</h3>
        {subtitle && <span className="muted small">{subtitle}</span>}

        {loading && <TextSkeleton lines={4} />}
        {!loading && details?.found && (
          <>
            <p>{details.description}</p>
            <a href={details.sourceUrl} target="_blank" rel="noreferrer" className="small source-link">
              Прочитај повеќе на {details.sourceName}{details.language === 'en' ? ' (англиски)' : ''} ↗
            </a>
          </>
        )}
        {!loading && result.failed && (
          <p className="muted small">
            Описот моментално не може да се вчита.{' '}
            <button type="button" className="link-button" onClick={() => setAttempt((a) => a + 1)}>
              Обиди се повторно
            </button>
          </p>
        )}
        {!loading && !result.failed && !details?.found && (
          <p className="muted small">Нема проверен опис за ова место.</p>
        )}
        {!loading && <MapLinks lat={place.lat} lon={place.lon} />}
      </div>
    </article>
  )
}
