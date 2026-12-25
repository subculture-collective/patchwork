const KM_PER_DEGREE = 111;

const round = (value: number, decimals: number): number => Number(value.toFixed(decimals));

const nearest = (value: number, step: number, limit: number): number =>
    round(Math.max(-limit, Math.min(limit, Math.round(value / step) * step)), 4);

/**
 * A position no finer than its stated precision. Rounding the result again changes nothing,
 * so an edit does not move a listing: the longitude step follows the rounded latitude.
 */
export const approximatePosition = (
    latitude: number,
    longitude: number,
    precisionKm: number,
): { latitude: number; longitude: number; precisionKm: number } => {
    const precision = round(precisionKm, 2);
    const roundedLatitude = nearest(latitude, precision / KM_PER_DEGREE, 90);
    const kmPerDegreeOfLongitude = Math.max(Math.cos((roundedLatitude * Math.PI) / 180) * KM_PER_DEGREE, 20);
    return {
        latitude: roundedLatitude,
        longitude: nearest(longitude, precision / kmPerDegreeOfLongitude, 180),
        precisionKm: precision,
    };
};
