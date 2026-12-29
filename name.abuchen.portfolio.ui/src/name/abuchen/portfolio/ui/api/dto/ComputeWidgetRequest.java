package name.abuchen.portfolio.ui.api.dto;

import java.util.Map;

/**
 * Body of POST widgets/compute: the settings of a widget that is not stored in
 * any dashboard.
 */
public class ComputeWidgetRequest
{
    private String type;
    private Map<String, String> configuration;
    private String reportingPeriodCode;

    public String getType()
    {
        return type;
    }

    public void setType(String type)
    {
        this.type = type;
    }

    public Map<String, String> getConfiguration()
    {
        return configuration;
    }

    public void setConfiguration(Map<String, String> configuration)
    {
        this.configuration = configuration;
    }

    public String getReportingPeriodCode()
    {
        return reportingPeriodCode;
    }

    public void setReportingPeriodCode(String reportingPeriodCode)
    {
        this.reportingPeriodCode = reportingPeriodCode;
    }
}
