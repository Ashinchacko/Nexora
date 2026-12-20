package nexora

import (
	"context"
	"encoding/json"
	"encoding/xml"
	"errors"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
)

const archNewsFeed = "https://archlinux.org/feeds/news/"

type archAdvisory struct {
	Packages []string `json:"packages"`
	Fixed    string   `json:"fixed"`
	Severity string   `json:"severity"`
	Issues   []string `json:"issues"`
}

var archCVE = regexp.MustCompile(`^CVE-[0-9]{4}-[0-9]{4,}$`)

func unavailableArchSecurity() archUpdateSecurity {
	return archUpdateSecurity{Status: "unavailable", Unfixed: []archVulnerability{}}
}

func (m *archUpdateMonitor) security(ctx context.Context, packages []archPackageUpdate) archUpdateSecurity {
	ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	output, _, code := m.run(ctx, nil, "/usr/bin/arch-audit", "--json", "--show-testing", "--color", "never",
		"--source", "https://security.archlinux.org/all.json")
	var advisories []archAdvisory
	if code != 0 || json.Unmarshal(output, &advisories) != nil || advisories == nil || len(advisories) > 4096 {
		return unavailableArchSecurity()
	}
	index := make(map[string]int, len(packages))
	for i, pkg := range packages {
		index[pkg.Name] = i
	}
	fixed := map[string]archVulnerability{}
	unfixed := map[string]archVulnerability{}
	for _, advisory := range advisories {
		if len(advisory.Packages) == 0 || (advisory.Fixed != "" && !archVersion.MatchString(advisory.Fixed)) {
			return unavailableArchSecurity()
		}
		for _, name := range advisory.Packages {
			if !archPackageName.MatchString(name) {
				return unavailableArchSecurity()
			}
			group := unfixed
			if i, exists := index[name]; exists && advisory.Fixed != "" {
				output, _, code := m.run(ctx, nil, "/usr/bin/vercmp", packages[i].AvailableVersion, advisory.Fixed)
				comparison, err := strconv.Atoi(strings.TrimSpace(string(output)))
				if err != nil || code != 0 {
					return unavailableArchSecurity()
				}
				if comparison >= 0 {
					group = fixed
				}
			}
			addArchVulnerability(group, name, advisory)
		}
	}
	for name, advisory := range fixed {
		pkg := &packages[index[name]]
		pkg.SecurityFix, pkg.Severity, pkg.CVEs = true, advisory.Severity, advisory.CVEs
	}
	result := make([]archVulnerability, 0, len(unfixed))
	for _, advisory := range unfixed {
		result = append(result, advisory)
	}
	slices.SortFunc(result, func(a, b archVulnerability) int { return strings.Compare(a.Name, b.Name) })
	count := len(fixed)
	return archUpdateSecurity{Status: "available", FixCount: &count, Unfixed: result}
}

func addArchVulnerability(group map[string]archVulnerability, name string, advisory archAdvisory) {
	const maxCVEs = 50
	entry := group[name]
	entry.Name = name
	severity := []string{"", "Low", "Medium", "High", "Critical"}
	if slices.Index(severity, advisory.Severity) > slices.Index(severity, entry.Severity) {
		entry.Severity = advisory.Severity
	}
	for _, cve := range advisory.Issues {
		if len(entry.CVEs) >= maxCVEs {
			break
		}
		if len(cve) <= 32 && archCVE.MatchString(cve) && !slices.Contains(entry.CVEs, cve) {
			entry.CVEs = append(entry.CVEs, cve)
		}
	}
	group[name] = entry
}

type archUpdateAnnouncement struct {
	Title          string    `json:"title"`
	URL            string    `json:"url"`
	PublishedAt    time.Time `json:"published_at"`
	RequiresReview bool      `json:"requires_review"`
}

type archUpdateNews struct {
	Status string                   `json:"status"`
	Items  []archUpdateAnnouncement `json:"items"`
}

func unavailableArchNews() archUpdateNews {
	return archUpdateNews{Status: "unavailable", Items: []archUpdateAnnouncement{}}
}

func fetchArchUpdateNews(ctx context.Context, now time.Time) archUpdateNews {
	client := http.Client{
		Timeout: 12 * time.Second,
		CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	r, err := http.NewRequestWithContext(ctx, http.MethodGet, archNewsFeed, nil)
	if err != nil {
		return unavailableArchNews()
	}
	r.Header.Set("User-Agent", "Nexora Arch Updates")
	resp, err := client.Do(r)
	if err != nil {
		return unavailableArchNews()
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return unavailableArchNews()
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, (512<<10)+1))
	if err != nil || len(body) > 512<<10 {
		return unavailableArchNews()
	}
	result, err := parseArchUpdateNews(body, now)
	if err != nil {
		return unavailableArchNews()
	}
	return result
}

var manualArchUpdate = regexp.MustCompile(`(?i)manual (intervention|action|step)|(^| )intervention (is )?(required|necessary)|requires? (a )?manual`)

func parseArchUpdateNews(body []byte, now time.Time) (archUpdateNews, error) {
	var feed struct {
		XMLName xml.Name `xml:"rss"`
		Channel *struct {
			Items []struct {
				Title       string `xml:"title"`
				Link        string `xml:"link"`
				Date        string `xml:"pubDate"`
				Description string `xml:"description"`
			} `xml:"item"`
		} `xml:"channel"`
	}
	if err := xml.Unmarshal(body, &feed); err != nil {
		return archUpdateNews{}, err
	}
	if feed.Channel == nil {
		return archUpdateNews{}, errors.New("missing Arch news channel")
	}
	news := archUpdateNews{Status: "available", Items: []archUpdateAnnouncement{}}
	seen := map[string]bool{}
	for _, item := range feed.Channel.Items {
		if len(news.Items) == 12 {
			break
		}
		title := strings.Join(strings.FieldsFunc(item.Title, func(r rune) bool {
			return unicode.IsSpace(r) || unicode.IsControl(r)
		}), " ")
		if len(title) == 0 || len(title) > 300 || len(item.Link) > 512 ||
			!manualArchUpdate.MatchString(title+" "+item.Description) {
			continue
		}
		link, err := url.Parse(strings.TrimSpace(item.Link))
		if err != nil || link.Scheme != "https" || link.Host != "archlinux.org" || link.User != nil ||
			!strings.HasPrefix(link.Path, "/news/") || link.RawQuery != "" || link.Fragment != "" || seen[link.String()] {
			continue
		}
		published, err := time.Parse(time.RFC1123Z, item.Date)
		if err != nil {
			published, err = time.Parse(time.RFC1123, item.Date)
		}
		if err != nil || published.Before(now.AddDate(0, 0, -120)) || published.After(now.Add(time.Hour)) {
			continue
		}
		seen[link.String()] = true
		news.Items = append(news.Items, archUpdateAnnouncement{
			Title: title, URL: link.String(), PublishedAt: published.UTC(), RequiresReview: true,
		})
	}
	slices.SortFunc(news.Items, func(a, b archUpdateAnnouncement) int { return b.PublishedAt.Compare(a.PublishedAt) })
	return news, nil
}
