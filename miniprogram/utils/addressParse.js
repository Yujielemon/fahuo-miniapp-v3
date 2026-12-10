// V48 地址智能识别：把一段粘贴文本拆成姓名 / 手机号 / 省市区 / 详细地址。
// 只做纯文本解析，不调任何接口、不直接保存，识别结果填进表单后仍需用户确认再点保存。
// 解析策略（关键词切分，不引入行政区划全量数据；小程序本身用微信内置 region 选择器，也没有现成的省市区列表可复用）：
// - 手机号：正则 1[3-9]\d{9}，只取第一个；数字间夹空格/短横线（如 138 0000 0000）先归并再匹配。
// - 省：`xx省` / `xx自治区` / 直辖市（北京/上海/天津/重庆，可带可不带“市”字）。
// - 市：省之后的第一个 `xx市/自治州/地区/盟`；直辖市没有下级市时，市与省相同。
// - 区县：市之后的第一个 `xx区/县/市（县级市）/旗`。
// - 详细地址：去掉手机号、省市区之后剩余的地址类文本。
// - 姓名：剩余文本按分隔符切词后，第一个 2-6 字、不含数字与地址关键词的词；
//   无分隔符的整段文本不从词内猜姓名（宁缺勿错，例如“姚家南路11号”不能把“姚家南”当姓名）。
// - 识别不出的字段留空，由调用方提示用户手动补全；绝不把猜错的结果硬填进去。

const PHONE_RE = /1[3-9]\d{9}/
const PROVINCE_RE = /([\u4e00-\u9fa5]{2,}?(?:省|自治区))|((?:北京|上海|天津|重庆)市?)/
const CITY_RE = /([\u4e00-\u9fa5]{2,}?(?:市|自治州|地区|盟))/
const DISTRICT_RE = /([\u4e00-\u9fa5]{1,}?(?:区|县|市|旗))/
const ADDRESS_KEYWORD_RE = /[路街巷道胡同村镇乡区县号栋幢座层室弄园苑场馆站港]|小区|大厦|广场|大院|宿舍|公寓|中心|学校|医院|酒店|商场|市场|工业园|开发区/
const LABEL_TOKENS = ['收货人', '收件人', '姓名', '电话', '手机', '地址', '收']
const MUNICIPALITIES = ['北京市', '上海市', '天津市', '重庆市']

function cleanToken(t) {
  return String(t || '').replace(/^[.,，、;；:：\s]+|[.,，、;；:：\s]+$/g, '')
}

function isNameToken(t) {
  const name = cleanToken(t).replace(/(先生|女士|小姐)$/, '')
  if (!/^[\u4e00-\u9fa5]{2,6}$/.test(name)) return ''
  if (ADDRESS_KEYWORD_RE.test(name)) return ''
  if (LABEL_TOKENS.indexOf(name) !== -1) return ''
  return name
}

function parseAddressText(raw) {
  const result = { recipientName: '', phone: '', province: '', city: '', district: '', detailAddress: '', missing: [] }
  if (raw == null) raw = ''
  // 归并数字间夹的空格/短横线（“138 0000 0000”→“13800000000”），其余分隔符统一为空格。
  let rest = String(raw).replace(/(\d)[\s\-]+(?=\d)/g, '$1').replace(/[，,、;；:：]/g, ' ').replace(/\s+/g, ' ').trim()
  if (!rest) {
    result.missing = ['recipientName', 'phone', 'province', 'city', 'district', 'detailAddress']
    return result
  }
  const phoneMatch = rest.match(PHONE_RE)
  if (phoneMatch) {
    result.phone = phoneMatch[0]
    // 只取第一个手机号，其余手机号也从文本中去掉，避免落进详细地址。
    rest = rest.replace(/1[3-9]\d{9}/g, ' ')
  }
  const provinceMatch = rest.match(PROVINCE_RE)
  if (provinceMatch) {
    result.province = provinceMatch[1] || provinceMatch[2]
    if (result.province && MUNICIPALITIES.indexOf(result.province) === -1 && MUNICIPALITIES.indexOf(result.province + '市') !== -1) result.province += '市'
    rest = rest.replace(provinceMatch[0], ' ')
  }
  const cityMatch = rest.match(CITY_RE)
  if (cityMatch) {
    result.city = cityMatch[1]
    rest = rest.replace(cityMatch[0], ' ')
  } else if (MUNICIPALITIES.indexOf(result.province) !== -1) {
    result.city = result.province
  }
  const districtMatch = rest.match(DISTRICT_RE)
  if (districtMatch) {
    result.district = districtMatch[1]
    rest = rest.replace(districtMatch[0], ' ')
  }
  // 剩余文本按分隔符切词：第一个“像姓名”的词是姓名，其余拼成详细地址。
  const tokens = rest.split(/\s+/).map(cleanToken).filter(function (t) { return t && LABEL_TOKENS.indexOf(t) === -1 })
  const detailParts = []
  tokens.forEach(function (t) {
    const name = isNameToken(t)
    if (name) {
      // 第一个像姓名的词是姓名；之后再出现像姓名的词（例如多余的联系人）不进详细地址，避免把人名硬塞进地址里。
      if (!result.recipientName) result.recipientName = name
      return
    }
    detailParts.push(t)
  })
  result.detailAddress = detailParts.join('')
  ;['recipientName', 'phone', 'province', 'city', 'district', 'detailAddress'].forEach(function (k) {
    if (!result[k]) result.missing.push(k)
  })
  return result
}

module.exports = { parseAddressText }
