export const codeHint = '英文字母开头，仅限英文字母、数字和下划线，最多 64 位。保存时转为大写。'

export function codeError(value) {
  return /^[A-Za-z][A-Za-z0-9_]{0,63}$/.test(value.trim()) ? '' : codeHint
}
