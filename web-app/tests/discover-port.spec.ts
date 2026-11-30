import { expect, test, type Page } from '@playwright/test'
import { openDiscover, signIn } from './helpers'

async function setup(page:Page) {
  await page.addInitScript(()=>{
    const original=window.fetch.bind(window)
    window.fetch=async(input,init)=>{
      const request=new Request(input,init),url=new URL(request.url)
      if(!url.pathname.startsWith('/api/v1/discover/'))return original(request)
      const calls=JSON.parse(sessionStorage.getItem('discover.calls')??'[]') as string[]
      calls.push(url.search);sessionStorage.setItem('discover.calls',JSON.stringify(calls))
      const state=window as unknown as {discoveryFail?:boolean}
      if(state.discoveryFail)return Response.json({message:'Metadata service unavailable. Retry shortly.'},{status:502})
      const year=url.searchParams.get('year'),page=Number(url.searchParams.get('page')??1)
      const tile={id:'tmdb:movie:11',kind:'movie',title:'Star Wars',year:1977,sources:[],is_favorite:false}
      return Response.json({tiles:year==='1999'?[]:[page===1?tile:{...tile,id:'tmdb:movie:1891',title:'The Empire Strikes Back'}],page,page_size:20,total:year==='1999'?null:40,has_more:page===1,coverage_note:'Metadata catalog coverage. Availability is checked separately.'})
    }
  })
  await signIn(page)
  await openDiscover(page)
  await expect(page.getByTestId('tile')).toHaveCount(2)
}
const requests=(page:Page)=>page.evaluate(()=>JSON.parse(sessionStorage.getItem('discover.calls')??'[]') as string[])
// The year is picked from a list (a remote does not type): the list is long, so it is searched.
async function pickYear(page:Page,year:string) {
  await page.getByRole('button',{name:/^Year/}).click()
  const dialog=page.getByRole('dialog',{name:'Year',exact:true})
  await dialog.getByLabel('Search year',{exact:true}).fill(year)
  await dialog.getByRole('button',{name:year,exact:true}).click()
  await expect(dialog).toHaveCount(0)
}

test('primary discovery preserves library routes and unavailable metadata without false Play',async({page})=>{
  await setup(page)
  await expect(page).toHaveURL(/\/discover\/movies$/)
  // No pages to turn: the second page arrived as the first was shown.
  await expect(page.getByTestId('tile').filter({hasText:'The Empire Strikes Back'})).toBeVisible()
  await expect(page.getByRole('button',{name:/Next page|Previous page/})).toHaveCount(0)
  expect((await requests(page)).some(q=>q.includes('page=2'))).toBe(true)
  await expect(page.getByTestId('tile').first()).toContainText('Not available here')
  await expect(page.getByRole('button',{name:'Play',exact:true})).toHaveCount(0)
  await page.getByRole('button',{name:'My library',exact:true}).click()
  await expect(page).toHaveURL(/\/browse\/movies$/)
  await expect(page.getByRole('button',{name:'Filter',exact:true})).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(page.getByTestId('discover')).toBeVisible()
  await expect(page.getByRole('button',{name:'My library',exact:true})).toHaveAttribute('data-focused','true')
  // Titles are found with the one search box in the bar: the catalog has no search of its own.
  await expect(page.getByTestId('discover').getByRole('button',{name:/search/i})).toHaveCount(0)
  await expect(page.getByRole('textbox',{name:/search/i})).toHaveCount(1)
})

test('keyboard sort picker opens on the choice in force and restores focus on Back; filters survive reload',async({page})=>{
  await setup(page)
  const sort=page.getByRole('button',{name:'Sort: Popular',exact:true})
  await expect(sort).toHaveAttribute('data-focused','true')
  await page.keyboard.press('Enter')
  const dialog=page.getByRole('dialog',{name:'Sort',exact:true})
  // A short list has no search field: focus is on the ticked choice.
  await expect(dialog.getByRole('textbox')).toHaveCount(0)
  await expect(dialog.getByRole('button',{name:'Popular',exact:true})).toHaveAttribute('data-focused','true')
  await expect(dialog.getByRole('button',{name:'Popular',exact:true})).toHaveAttribute('aria-pressed','true')
  await page.keyboard.press('Escape');await expect(sort).toHaveAttribute('data-focused','true')
  await page.keyboard.press('Enter')
  await expect(dialog.getByRole('button',{name:'Popular',exact:true})).toHaveAttribute('data-focused','true')
  await page.keyboard.press('ArrowDown')
  await expect(dialog.getByRole('button',{name:'Top rated',exact:true})).toHaveAttribute('data-focused','true')
  await page.keyboard.press('Enter')
  await expect(page.getByRole('button',{name:'Sort: Top rated',exact:true})).toHaveAttribute('data-focused','true')
  await pickYear(page,'1977')
  await expect.poll(async()=> (await requests(page)).at(-1)).toContain('year=1977')
  await expect.poll(()=>page.evaluate(()=>JSON.parse(sessionStorage.getItem('mock.prefs.p2')??'{}')['discoverFilters.v1.movies']?.year)).toBe('1977')
  await page.reload();await expect(page.getByRole('button',{name:'Year: 1977',exact:true})).toBeVisible()
  await expect(page.getByRole('button',{name:'Sort: Top rated',exact:true})).toBeVisible()
  await expect(page.locator('.fx[data-focused="true"]')).toHaveCount(1)
  // Clear filters puts everything back and hands focus to the first filter.
  await page.getByRole('button',{name:'Clear filters',exact:true}).click()
  await expect(page.getByRole('button',{name:'Sort: Popular',exact:true})).toHaveAttribute('data-focused','true')
  await expect(page.getByRole('button',{name:'Year: Any year',exact:true})).toBeVisible()
  await expect(page.getByRole('button',{name:'Clear filters',exact:true})).toHaveCount(0)
})

test('the year list has no pages: a remote walking down it finds more rows already there',async({page})=>{
  await setup(page)
  await page.getByRole('button',{name:/^Year/}).click()
  const dialog=page.getByRole('dialog',{name:'Year',exact:true})
  const rows=dialog.getByRole('group',{name:'Year',exact:true}).getByRole('button')
  await expect(rows).toHaveCount(40)
  await expect(dialog.getByRole('button',{name:/Next page|Previous page/})).toHaveCount(0)
  await expect(rows.first()).toHaveAttribute('data-focused','true')
  for(let i=0;i<45;i++)await page.keyboard.press('ArrowDown')
  // Forty-five steps down is past the first forty: the list grew before the walk reached its end.
  expect(await rows.count()).toBeGreaterThan(40)
  await expect(rows.nth(45)).toHaveAttribute('data-focused','true')
})

test('pages with nothing this profile may see are passed over without inventing totals',async({page})=>{
  await setup(page);await pickYear(page,'1999')
  await expect(page.getByText('Nothing to show yet',{exact:true})).toBeVisible()
  // Both empty pages were asked for; no total is shown for a count the server does not give.
  expect((await requests(page)).filter(q=>q.includes('year=1999')).some(q=>q.includes('page=2'))).toBe(true)
  await expect(page.getByTestId('discover').getByText(/\d titles$/)).toHaveCount(0)
  await expect(page.getByRole('button',{name:/Next page|Previous page/})).toHaveCount(0)
})

test('a half-typed year saved by the old text field is no year, and service failure offers retry',async({page})=>{
  await setup(page)
  await page.evaluate(()=>sessionStorage.setItem('mock.prefs.p2',JSON.stringify({'discoverFilters.v1.movies':{sort:'popular',year:'12',page:1,source:'',language:'mine'}})))
  await page.reload()
  await expect(page.getByRole('button',{name:'Year: Any year',exact:true})).toBeVisible()
  await expect(page.getByTestId('tile')).toHaveCount(2)
  expect((await requests(page)).at(-1)).not.toContain('year=')
  await page.evaluate(()=>{(window as unknown as {discoveryFail:boolean}).discoveryFail=true})
  await pickYear(page,'2001')
  await expect(page.getByText(/Metadata service unavailable/)).toBeVisible()
  await page.evaluate(()=>{(window as unknown as {discoveryFail:boolean}).discoveryFail=false})
  await page.getByRole('button',{name:'Try again',exact:true}).click()
  await expect(page.getByTestId('tile')).toHaveCount(2)
})

test('mobile layout fits and source/language scope never hides metadata',async({page})=>{
  await page.setViewportSize({width:390,height:844});await setup(page)
  await page.getByRole('button',{name:'Languages: My languages',exact:true}).click()
  await page.getByRole('button',{name:'All languages',exact:true}).click()
  await expect.poll(async()=> (await requests(page)).at(-1)).toContain('language=all')
  await expect(page.getByTestId('tile')).toHaveCount(2)
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true)
  await page.screenshot({path:'/tmp/streamhub-discover-mobile.png',fullPage:true})
})

test('profile change uses its own saved discovery filters and never reuses the prior profile year',async({page})=>{
  await setup(page);await pickYear(page,'1977')
  await expect.poll(()=>page.evaluate(()=>JSON.parse(sessionStorage.getItem('mock.prefs.p2')??'{}')['discoverFilters.v1.movies']?.year)).toBe('1977')
  await page.evaluate(async()=>{
    const path='/src/store/session.ts';const {useSession}=await import(/* @vite-ignore */ path)
    await fetch('/api/v1/disclaimer/accept',{method:'POST',headers:{authorization:'Bearer mock-access-p1'}})
    const profiles=await (await fetch('/api/v1/profiles')).json()
    const owner=profiles.find((p:{id:string})=>p.id==='p1')
    sessionStorage.setItem('mock.prefs.p1',JSON.stringify({'discoverFilters.v1.movies':{sort:'newest',year:'2005',page:1,source:'',language:'all'}}))
    useSession.getState().setSession('mock-access-p1','mock-refresh-p1',{...owner,disclaimer_accepted_version:'1.0'})
  })
  await expect(page.getByRole('button',{name:'Year: 2005',exact:true})).toBeVisible()
  await expect(page.getByRole('button',{name:'Sort: Newest',exact:true})).toBeVisible()
  await expect.poll(async()=> (await requests(page)).at(-1)).toContain('year=2005')
})

test('default metadata fixtures support bar navigation and source scope without filtering out titles',async({page})=>{
  await signIn(page)
  // Movies and Shows in the bar are the library; the metadata catalog is a step from the search page.
  await page.getByRole('link',{name:'Movies',exact:true}).click()
  await expect(page).toHaveURL(/\/browse\/movies$/)
  await openDiscover(page)
  await expect(page.getByTestId('tile')).toHaveCount(12)
  await page.getByRole('button',{name:'Source: All sources',exact:true}).click()
  await page.getByRole('button',{name:'IPTV Provider',exact:true}).click()
  await expect(page.getByTestId('tile')).toHaveCount(12)
  await expect(page.getByTestId('tile').filter({hasText:'Harbor Lights'})).toContainText('Not available here')
  await openDiscover(page,'shows')
  await expect(page.getByTestId('tile')).toHaveCount(6)
  await expect(page.getByTestId('discover')).toContainText('Synthetic metadata fixture catalog')
})
