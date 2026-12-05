const neighborCount = 20

function median(values) {
  values.sort((a, b) => a - b)
  const upper = Math.floor(values.length / 2)
  return (values[upper] + values[Math.floor((values.length - 1) / 2)]) / 2
}

export function medianTrack(coordinates) {
  return coordinates.map((center, index) => {
    const window = coordinates.slice(Math.max(0, index - neighborCount), index + neighborCount + 1)
    // Unwrap longitudes around the center point before sorting near the date line.
    const longitudeOffsets = window.map(({ lng }) => (lng - center.lng + 540) % 360 - 180)
    const lng = (center.lng + median(longitudeOffsets) + 540) % 360 - 180
    return { lat: median(window.map(point => point.lat)), lng }
  })
}
