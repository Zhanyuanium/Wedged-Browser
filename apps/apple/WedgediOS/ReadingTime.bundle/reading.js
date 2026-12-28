(async () => {
  const output = document.querySelector('output')
  try {
    const [tab] = await browser.tabs.query({ active: true, currentWindow: true })
    const [{ result }] = await browser.scripting.executeScript({
      target: { tabId: tab.id },
      func: () => [...new Intl.Segmenter(undefined, {granularity: 'word'})
        .segment(document.body.innerText)].filter(part => part.isWordLike).length
    })
    output.textContent = result + ' words \u00b7 ' + Math.ceil(result / 220) + ' min'
  } catch {
    output.textContent = 'Open a web page and try again.'
  }
})()
