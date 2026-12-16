package dev.proxyidentity.config;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** 不可变的单次配置快照。 */
public final class Policy {
    public final boolean enabled;
    public final boolean debug;
    public final boolean requireHeader;
    public final boolean acceptV1;
    public final boolean acceptV2;
    public final boolean allowStatus;
    public final int timeoutMillis;
    public final int bstatsId;
    public final boolean checkUpdates;
    public final List<String> blockedCountries;
    public final List<String> blockedCountryCodes;
    final List<Cidr> trustedProxies;
    final List<Cidr> blockedIps;
    interface CountryLookup { String country(InetAddress address); }
    private final CountryLookup countryLookup;

    Policy(boolean enabled, boolean debug, boolean requireHeader, boolean acceptV1, boolean acceptV2,
           boolean allowStatus, int timeoutMillis, int bstatsId, boolean checkUpdates, List<Cidr> trustedProxies,
           List<Cidr> blockedIps, List<String> blockedCountries, CountryLookup countryLookup) {
        this.enabled = enabled;
        this.debug = debug;
        this.requireHeader = requireHeader;
        this.acceptV1 = acceptV1;
        this.acceptV2 = acceptV2;
        this.allowStatus = allowStatus;
        this.timeoutMillis = timeoutMillis;
        this.bstatsId = bstatsId;
        this.checkUpdates = checkUpdates;
        this.trustedProxies = Collections.unmodifiableList(new ArrayList<Cidr>(trustedProxies));
        this.blockedIps = Collections.unmodifiableList(new ArrayList<Cidr>(blockedIps));
        this.blockedCountries = Collections.unmodifiableList(new ArrayList<String>(blockedCountries));
        this.blockedCountryCodes = this.blockedCountries;
        this.countryLookup = countryLookup;
    }

    public boolean trusts(InetAddress address) {
        return matches(trustedProxies, address);
    }

    public boolean permits(InetAddress address) {
        return !matches(blockedIps, address) && (blockedCountries.isEmpty() || countryLookup == null || !blocksCountry(countryLookup.country(address)));
    }

    boolean blocksCountry(String country) {
        return country != null && blockedCountries.contains(country.toUpperCase(Locale.ROOT));
    }

    private static boolean matches(List<Cidr> ranges, InetAddress address) {
        for (Cidr range : ranges) if (range.contains(address)) return true;
        return false;
    }
}
