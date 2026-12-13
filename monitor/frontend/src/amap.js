let loading

function loadApi(key) {
  if (window.AMap?.Map) return Promise.resolve(window.AMap)
  loading ||= new Promise((resolve, reject) => {
    window._AMapSecurityConfig = { serviceHost: location.origin + '/_AMapService' }
    const script = document.createElement('script')
    const url = new URL('https://webapi.amap.com/maps')
    url.search = new URLSearchParams({ v: '2.0', key })
    script.src = url.href
    function fail() {
      clearTimeout(timeout)
      script.remove()
      reject(new Error('高德地图加载失败'))
    }
    const timeout = setTimeout(fail, 9000)
    script.onerror = fail
    script.onload = () => {
      if (!window.AMap?.Map) return fail()
      clearTimeout(timeout)
      resolve(window.AMap)
    }
    document.head.append(script)
  }).catch(error => {
    loading = undefined
    throw error
  })
  return loading
}

// Use the same coordinate offset as the decoder's inverse conversion.
export function displayCoordinate({ lat, lng }) {
  if (lng < 72.004 || lng > 137.8347 || lat < .8293 || lat > 55.8271) return [lng, lat]
  const wave = (value, frequency, amplitude) =>
    Math.sin(value * frequency * Math.PI) * amplitude * 2 / 3
  const x = lng - 105, y = lat - 35
  const common = wave(x, 6, 20) + wave(x, 2, 20)
  const north = -100 + 2*x + 3*y + .2*y*y + .1*x*y + .2*Math.sqrt(Math.abs(x))
    + common + wave(y, 1, 20) + wave(y, 1/3, 40) + wave(y, 1/12, 160) + wave(y, 1/30, 320)
  const east = 300 + x + 2*y + .1*x*x + .1*x*y + .1*Math.sqrt(Math.abs(x))
    + common + wave(x, 1, 20) + wave(x, 1/3, 40) + wave(x, 1/12, 150) + wave(x, 1/30, 300)
  const a = 6378245, eccentricity = .00669342162296594323
  const radians = lat * Math.PI / 180
  const magic = 1 - eccentricity * Math.sin(radians) ** 2
  const root = Math.sqrt(magic)
  return [
    lng + east * root * 180 / (a * Math.cos(radians) * Math.PI),
    lat + north * magic * root * 180 / (a * (1 - eccentricity) * Math.PI)
  ]
}

export function trackCoordinate({ latitude, longitude }, sourceIsGcj02, targetIsGcj02) {
  const coordinate = { lat: latitude, lng: longitude }
  if (sourceIsGcj02 === targetIsGcj02) return coordinate
  if (targetIsGcj02) {
    const [lng, lat] = displayCoordinate(coordinate)
    return { lat, lng }
  }
  for (let i = 0; i < 3; i++) {
    const [lng, lat] = displayCoordinate(coordinate)
    coordinate.lng += longitude - lng
    coordinate.lat += latitude - lat
  }
  return coordinate
}

export async function createAmap(element, key, signal) {
  const api = await loadApi(key)
  signal.throwIfAborted()
  const street = api.createDefaultLayer()
  const satellite = new api.TileLayer.Satellite()
  const map = new api.Map(element, {
    viewMode: '2D', center: [105, 35], zoom: 4, scrollWheel: true, resizeEnable: true, layers: [street]
  })
  try {
    await new Promise((resolve, reject) => {
      const timeout = setTimeout(() => finish(new Error('高德底图未完成加载')), 9000)
      const complete = () => finish()
      const abort = () => finish(signal.reason)
      function finish(error) {
        clearTimeout(timeout)
        map.off('complete', complete)
        signal.removeEventListener('abort', abort)
        if (error) reject(error)
        else resolve()
      }
      map.on('complete', complete)
      signal.addEventListener('abort', abort, { once: true })
    })
  } catch (error) {
    map.destroy()
    throw error
  }
  const popup = new api.InfoWindow({ offset: new api.Pixel(0, -14) })
  const gatewayPopup = new api.InfoWindow({ anchor: 'top-center', offset: new api.Pixel(0, 16) })
  let overlays = []
  function add(overlay) {
    overlays.push(overlay)
    map.add(overlay)
    return overlay
  }
  function bind(overlay, position, content) {
    overlay.on('click', () => {
      gatewayPopup.close()
      popup.setContent(content)
      popup.open(map, position)
    })
  }
  return {
    gateway(coordinate, makeMarker) {
      const position = displayCoordinate(coordinate)
      const content = makeMarker(panel => {
        popup.close()
        gatewayPopup.setContent(panel)
        gatewayPopup.open(map, position)
      })
      return add(new api.Marker({
        position, content, anchor: 'center', offset: new api.Pixel(0, 0), zIndex: 130
      }))
    },
    line(path, color) {
      add(new api.Polyline({
        path: path.map(({ lat, lng }) => [lng, lat]), strokeColor: color, strokeWeight: 3,
        isOutline: true, outlineColor: '#fff', borderWeight: 2, lineJoin: 'round', lineCap: 'round',
        bubble: true, zIndex: 20
      }))
    },
    marker(coordinate, icon, title, label, endpoint, content) {
      const position = [coordinate.lng, coordinate.lat]
      if (label) {
        label.className = 'track-endpoint amap-endpoint'
        label.classList.toggle('amap-endpoint-start', endpoint === '起点')
        icon.append(label)
      }
      const marker = add(new api.Marker({
        position, content: icon, anchor: 'center', offset: new api.Pixel(0, 0),
        title, zIndex: endpoint ? 120 : 100
      }))
      bind(marker, position, content)
    },
    clear() {
      popup.close()
      gatewayPopup.close()
      map.remove(overlays)
      overlays = []
    },
    resize() { map.resize?.() },
    fit() {
      if (overlays.length) map.setFitView(overlays, true, [26, 55, 26, 55], 16)
    },
    basemap(type) {
      map.setLayers([type === 'satellite' ? satellite : street])
    },
    destroy() {
      map.destroy()
    }
  }
}
