export function fieldLabel({ name, label }) {
  const title = label?.trim()
  return title && title !== name ? title + ' · ' + name : name
}
