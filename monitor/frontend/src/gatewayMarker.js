function gatewayPin(name, select) {
  const button = document.createElement('button')
  button.type = 'button'
  button.className = 'gateway-pin'
  button.title = name
  button.setAttribute('aria-label', name)
  const symbol = document.createElement('i')
  symbol.setAttribute('aria-hidden', 'true')
  button.append(symbol)
  button.addEventListener('click', event => {
    event.stopPropagation()
    select()
  })
  return button
}

export function gatewayMarker(site, select) {
  const marker = document.createElement('div')
  marker.className = 'gateway-map-marker'
  if (site.length === 1) {
    marker.append(gatewayPin(site[0].name, () => select(site[0])))
    return marker
  }
  const toggle = document.createElement('button')
  toggle.type = 'button'
  toggle.className = 'gateway-cluster-count'
  toggle.textContent = site.length
  toggle.setAttribute('aria-label', site.length + ' 台同址网关')
  toggle.setAttribute('aria-expanded', 'false')
  const branches = document.createElement('div')
  branches.className = 'gateway-cluster-branches'
  branches.hidden = true
  for (const [index, gateway] of site.entries()) {
    const angle = site.length === 2 ? (index ? -32 : -148) : -90 + index * 360 / site.length
    const radius = Math.max(50, site.length * 6)
    const radians = angle * Math.PI / 180
    const branch = document.createElement('div')
    branch.className = 'gateway-cluster-branch'
    branch.style.setProperty('--gateway-angle', angle + 'deg')
    branch.style.setProperty('--gateway-radius', radius + 'px')
    branch.style.setProperty('--gateway-x', Math.cos(radians) * radius + 'px')
    branch.style.setProperty('--gateway-y', Math.sin(radians) * radius + 'px')
    branch.append(gatewayPin(gateway.name, () => select(gateway)))
    branches.append(branch)
  }
  toggle.addEventListener('click', event => {
    event.stopPropagation()
    branches.hidden = !branches.hidden
    toggle.setAttribute('aria-expanded', String(!branches.hidden))
  })
  marker.append(toggle, branches)
  return marker
}
