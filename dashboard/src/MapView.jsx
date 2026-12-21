import { useEffect, useRef, useState } from 'react';

const MAPS_KEY = (import.meta.env.VITE_GOOGLE_MAPS_API_KEY || '').trim();
let mapsPromise = null;

function loadMaps(key) {
  if (window.google?.maps) return Promise.resolve(window.google.maps);
  if (!mapsPromise) {
    mapsPromise = new Promise((resolve, reject) => {
      const cb = '__pfMapsReady';
      window[cb] = () => resolve(window.google.maps);
      const script = document.createElement('script');
      script.src = `https://maps.googleapis.com/maps/api/js?key=${encodeURIComponent(key)}&loading=async&callback=${cb}`;
      script.async = true;
      script.defer = true;
      script.onerror = () => reject(new Error('Google Maps failed to load'));
      document.head.appendChild(script);
    });
  }
  return mapsPromise;
}

/**
 * Google Maps view with a marker and an accuracy circle. If no API key is
 * configured (or Maps fails to load) it degrades to coordinates + map links.
 */
export default function MapView({ latitude, longitude, accuracy }) {
  const holderRef = useRef(null);
  const mapRef = useRef(null);
  const markerRef = useRef(null);
  const circleRef = useRef(null);
  const [status, setStatus] = useState(MAPS_KEY ? 'loading' : 'no-key');

  useEffect(() => {
    if (!MAPS_KEY) {
      setStatus('no-key');
      return undefined;
    }
    let cancelled = false;
    setStatus('loading');
    loadMaps(MAPS_KEY)
      .then((maps) => {
        if (cancelled || !holderRef.current) return;
        const center = { lat: latitude, lng: longitude };
        const radius = Math.min(Math.max(Number(accuracy) || 10, 5), 5000);

        if (!mapRef.current) {
          mapRef.current = new maps.Map(holderRef.current, {
            center,
            zoom: 16,
            mapTypeControl: false,
            streetViewControl: false,
            fullscreenControl: false,
          });
          markerRef.current = new maps.Marker({ map: mapRef.current, position: center });
          circleRef.current = new maps.Circle({
            map: mapRef.current,
            center,
            radius,
            fillOpacity: 0.12,
            strokeOpacity: 0.45,
          });
        }
        markerRef.current.setPosition(center);
        circleRef.current.setCenter(center);
        circleRef.current.setRadius(radius);

        const latDelta = radius / 111320;
        const lngDelta = radius / (111320 * Math.max(0.2, Math.cos((latitude * Math.PI) / 180)));
        const bounds = new maps.LatLngBounds();
        bounds.extend({ lat: latitude + latDelta, lng: longitude + lngDelta });
        bounds.extend({ lat: latitude - latDelta, lng: longitude - lngDelta });
        mapRef.current.fitBounds(bounds, 64);
        setStatus('ready');
      })
      .catch(() => {
        if (!cancelled) setStatus('failed');
      });
    return () => {
      cancelled = true;
    };
  }, [latitude, longitude, accuracy]);

  if (status === 'no-key' || status === 'failed') {
    return (
      <div className="map-fallback">
        <div className="map-pin" aria-hidden="true">●</div>
        <div>
          <strong>
            {latitude.toFixed(5)}, {longitude.toFixed(5)}
          </strong>
          <p>
            {status === 'no-key'
              ? 'Google Maps key not configured (VITE_GOOGLE_MAPS_API_KEY).'
              : 'Google Maps could not be loaded.'}
          </p>
          <a
            href={`https://www.google.com/maps/search/?api=1&query=${latitude},${longitude}`}
            target="_blank"
            rel="noreferrer"
          >
            Open in Google Maps
          </a>
          {' · '}
          <a
            href={`https://www.openstreetmap.org/?mlat=${latitude}&mlon=${longitude}#map=17/${latitude}/${longitude}`}
            target="_blank"
            rel="noreferrer"
          >
            OpenStreetMap
          </a>
        </div>
      </div>
    );
  }

  return <div className="map" ref={holderRef} aria-label="Map showing the phone's location" />;
}
